package viaduct.engine.runtime2.execution

import graphql.ExecutionResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import viaduct.engine.EngineConfiguration
import viaduct.engine.api.EngineSchema
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.featureTestDefault
import viaduct.engine.runtime.execution.QueryExecutionContract
import viaduct.engine.runtime.execution.QueryRunner
import viaduct.engine.runtime2.execution.testing.runRuntime2FeatureTest
import viaduct.graphql.test.assertJson
import viaduct.service.api.spi.FlagManager

interface Engine2QueryExecutionContract : QueryExecutionContract {
    /** Whether `runContractTest` cases run with ENGINE2_BATCHING enabled. */
    val batchingEnabled: Boolean get() = false

    @Test
    fun `alternates are paired with disabled tests`() {
        assertEquals(emptyList<String>(), alternatePairingViolations(collectAlternateMarks(this::class.java)))
    }

    override fun executeQuery(
        module: EngineTestModule,
        query: String,
    ): ExecutionResult {
        lateinit var result: ExecutionResult
        module.runRuntime2FeatureTest { result = runQuery(query) }
        return result
    }

    override fun assertQuery(
        module: EngineTestModule,
        query: String,
        expectedJson: String,
    ) {
        module.runRuntime2FeatureTest {
            runQuery(query).assertJson(expectedJson)
        }
    }

    override fun assertQuery(
        module: EngineTestModule,
        query: String,
        expectedJson: String,
        withoutDefaultQueryNodeResolvers: Boolean,
    ) {
        module.runRuntime2FeatureTest(withoutDefaultQueryNodeResolvers = withoutDefaultQueryNodeResolvers) {
            runQuery(query).assertJson(expectedJson)
        }
    }

    override fun assertQuery(
        module: EngineTestModule,
        schema: EngineSchema,
        query: String,
        expectedJson: String,
    ) {
        module.runRuntime2FeatureTest(schema = schema) {
            runQuery(query).assertJson(expectedJson)
        }
    }

    override fun assertQueryWithTimeout(
        module: EngineTestModule,
        query: String,
        expectedJson: String,
    ) {
        module.runRuntime2FeatureTest {
            runQueryWithTimeout(query, timeoutMillis = 2_000).assertJson(expectedJson)
        }
    }

    override fun runQueryTest(
        module: EngineTestModule,
        withoutDefaultQueryNodeResolvers: Boolean,
        schema: EngineSchema?,
        engineConfig: EngineConfiguration?,
        block: (QueryRunner) -> Unit,
    ) {
        val config = engineConfig ?: EngineConfiguration.featureTestDefault
        val flags = object : FlagManager by config.flagManager {
            override fun isEnabled(flag: FlagManager.Flag): Boolean = (batchingEnabled && flag == FlagManager.Flags.ENGINE2_BATCHING) || config.flagManager.isEnabled(flag)
        }
        module.runRuntime2FeatureTest(withoutDefaultQueryNodeResolvers, schema, config.copy(flagManager = flags)) {
            block(
                QueryRunner(
                    { query, variables -> runQuery(query, variables) },
                    { query, variables, timeoutMillis -> runQueryWithTimeout(query, variables, timeoutMillis) },
                    engine,
                )
            )
        }
    }
}
