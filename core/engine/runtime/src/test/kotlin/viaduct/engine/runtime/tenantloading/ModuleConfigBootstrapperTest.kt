package viaduct.engine.runtime.tenantloading

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import viaduct.bootstrap.ExecutionRegistryConfigFile
import viaduct.bootstrap.FieldEntryConfig
import viaduct.bootstrap.InjectionStrategy
import viaduct.bootstrap.NodeEntryConfig
import viaduct.engine.api.EngineSchema
import viaduct.engine.api.bootstrap.executionregistry.ModuleConfigSource
import viaduct.engine.api.spi.ExecutorFactory
import viaduct.engine.api.spi.FieldResolverExecutor
import viaduct.engine.api.spi.NodeResolverExecutor
import viaduct.service.api.spi.CodeInjector
import viaduct.service.api.spi.InputStreamSource
import viaduct.service.api.spi.TenantModuleInjectorFactory

class ModuleConfigBootstrapperTest {
    private fun source(
        tenantName: String,
        name: String,
        apiName: String = "kotlin",
        bootstrapClass: Class<*>? = null,
        injectionStrategy: InjectionStrategy = InjectionStrategy.SE_DEFINED,
        executorFactory: Class<out ExecutorFactory> = TestExecutorFactory::class.java,
    ): ModuleConfigSource =
        ModuleConfigSource.from(
            InputStreamSource.fromString(
                """
                {
                  "version": "${ExecutionRegistryConfigFile.CURRENT_VERSION}",
                  "tenantName": "$tenantName",
                  "apiName": "$apiName",
                  "executorFactory": "${executorFactory.name}",
                  "injectionStrategy": "$injectionStrategy",
                  ${bootstrapClass?.let { "\"bootstrapClass\": \"${it.name}\"," } ?: ""}
                  "nodes": [],
                  "fields": []
                }
                """.trimIndent(),
                name = name,
            ),
        )

    @Test
    fun `rebuilding registries reuses the captured config without reopening its source`(): Unit =
        runTest {
            val original = source("alpha", "single-read", bootstrapClass = TestBootstrapClass::class.java)
            var opened = false
            val snapshot = ModuleConfigSource.from(
                InputStreamSource {
                    check(!opened) { "Config source was reopened" }
                    opened = true
                    original.source.openStream()
                }
            )
            val recording = RecordingTenantModuleInjectorFactory()
            val bootstrapper = ModuleConfigBootstrapper(recording)

            assertEquals(1, bootstrapper.bootstrap(listOf(snapshot)).size)
            assertEquals(1, bootstrapper.bootstrap(listOf(snapshot)).size)
            assertEquals(
                listOf("alpha" to TestBootstrapClass::class.java, "alpha" to TestBootstrapClass::class.java),
                recording.calls,
            )
        }

    @Test
    fun `a tenant with multiple sources is bootstrapped exactly once`(): Unit =
        runTest {
            val recording = RecordingTenantModuleInjectorFactory()
            // A single tenant contributes two configs from different tenant APIs (same tenantName).
            val bootstrappers = ModuleConfigBootstrapper(tenantModuleInjectorFactory = recording).bootstrap(
                listOf(
                    source(tenantName = "alpha", name = "com.example.alpha", apiName = "kotlin"),
                    source(tenantName = "alpha", name = "com.example.alpha.other", apiName = "other"),
                ),
            )

            // bootstrap() honors the once-per-tenant SPI contract despite two sources...
            assertEquals(listOf("alpha" to null), recording.calls)
            // ...but still produces one module bootstrapper per source.
            assertEquals(2, bootstrappers.size)
        }

    @Test
    fun `distinct tenants are each bootstrapped once`(): Unit =
        runTest {
            val recording = RecordingTenantModuleInjectorFactory()
            ModuleConfigBootstrapper(tenantModuleInjectorFactory = recording).bootstrap(
                listOf(
                    source(tenantName = "alpha", name = "com.example.alpha"),
                    source(tenantName = "beta", name = "com.example.beta"),
                    source(tenantName = "alpha", name = "com.example.alpha.other", apiName = "other"),
                ),
            )

            assertEquals(listOf("alpha" to null, "beta" to null), recording.calls)
        }

    @Test
    fun `the tenant bootstrap class is carried through from the source that declares it`(): Unit =
        runTest {
            val recording = RecordingTenantModuleInjectorFactory()
            ModuleConfigBootstrapper(tenantModuleInjectorFactory = recording).bootstrap(
                listOf(
                    source(tenantName = "alpha", name = "com.example.alpha"),
                    source(
                        tenantName = "alpha",
                        name = "com.example.alpha.other",
                        apiName = "other",
                        bootstrapClass = TestBootstrapClass::class.java,
                    ),
                ),
            )

            assertEquals(listOf("alpha" to TestBootstrapClass::class.java), recording.calls)
        }

    @Test
    fun `two sources claiming the same config key throw`() {
        val recording = RecordingTenantModuleInjectorFactory()

        // The bootstrapper is the choke point every source producer converges on, so it rejects
        // duplicate <tenantName, apiName> keys regardless of which producer built the list.
        val ex = assertThrows<IllegalArgumentException> {
            runTest {
                ModuleConfigBootstrapper(tenantModuleInjectorFactory = recording).bootstrap(
                    listOf(
                        source(tenantName = "alpha", name = "com.example.alpha"),
                        source(tenantName = "alpha", name = "com.example.alpha.duplicate"),
                    ),
                )
            }
        }
        assertEquals(true, ex.message!!.contains("<alpha, kotlin>"), ex.message)
    }

    @Test
    fun `conflicting bootstrap classes for one tenant throw`() {
        val recording = RecordingTenantModuleInjectorFactory()

        assertThrows<IllegalArgumentException> {
            runTest {
                ModuleConfigBootstrapper(tenantModuleInjectorFactory = recording).bootstrap(
                    listOf(
                        source(
                            tenantName = "alpha",
                            name = "com.example.alpha",
                            bootstrapClass = TestBootstrapClass::class.java,
                        ),
                        source(
                            tenantName = "alpha",
                            name = "com.example.alpha.other",
                            apiName = "other",
                            bootstrapClass = OtherTestBootstrapClass::class.java,
                        ),
                    ),
                )
            }
        }
    }

    @Test
    fun `mixed manifests for one tenant receive their own injector after service bootstrap completes`(): Unit =
        runTest {
            val serviceInjector = TestServiceCodeInjector()
            val calls = mutableListOf<String>()
            val factory = object : TenantModuleInjectorFactory {
                override suspend fun bootstrap(
                    tenantName: String,
                    tenantBootstrapClass: Class<*>?
                ): CodeInjector {
                    assertSame(TestBootstrapClass::class.java, tenantBootstrapClass)
                    calls += tenantName
                    return serviceInjector
                }

                override suspend fun onBootstrapComplete() {
                    serviceInjector.ready = true
                }
            }
            val registries = ModuleConfigBootstrapper(factory).bootstrap(
                listOf(
                    source(
                        tenantName = "alpha",
                        name = "service",
                        bootstrapClass = TestBootstrapClass::class.java,
                        executorFactory = ServiceInjectionTestExecutorFactory::class.java,
                    ),
                    defaultInjectedSource("alpha"),
                ),
            )

            assertEquals(listOf("alpha"), calls)
            assertEquals(2, registries.size)
        }

    @Test
    fun `default injected manifests load without a service factory`(): Unit =
        runTest {
            val manifests = ModuleConfigBootstrapper(null).bootstrap(listOf(defaultInjectedSource("alpha")))

            assertEquals(1, manifests.size)
        }

    @Test
    fun `default injected manifests skip tenant bootstrap and complete the configured service lifecycle once`(): Unit =
        runTest {
            var completions = 0
            val factory = object : TenantModuleInjectorFactory {
                override suspend fun bootstrap(
                    tenantName: String,
                    tenantBootstrapClass: Class<*>?
                ): CodeInjector = error("Unexpected service bootstrap for $tenantName")

                override suspend fun onBootstrapComplete() {
                    completions++
                }
            }
            val manifests = ModuleConfigBootstrapper(factory).bootstrap(listOf(defaultInjectedSource("alpha")))

            assertEquals(1, completions)
            assertEquals(1, manifests.size)
        }

    private fun defaultInjectedSource(tenantName: String): ModuleConfigSource =
        source(
            tenantName,
            name = "supplemental",
            apiName = "dev.test.supplemental:dev.test.supplemental.gradle.plugin",
            injectionStrategy = InjectionStrategy.NONE,
            executorFactory = DefaultInjectionTestExecutorFactory::class.java,
        )
}

class OtherTestBootstrapClass

class TestExecutorFactory(
    @Suppress("UNUSED_PARAMETER") injector: CodeInjector,
    @Suppress("UNUSED_PARAMETER") registry: ExecutionRegistryConfigFile,
) : ExecutorFactory {
    override fun createFieldResolverExecutor(
        configData: FieldEntryConfig,
        schema: EngineSchema
    ): FieldResolverExecutor = throw UnsupportedOperationException("not needed for bootstrapper tests")

    override fun createNodeResolverExecutor(
        configData: NodeEntryConfig,
        schema: EngineSchema
    ): NodeResolverExecutor = throw UnsupportedOperationException("not needed for bootstrapper tests")
}

class TestServiceCodeInjector : CodeInjector by CodeInjector.Naive {
    var ready: Boolean = false
}

class ServiceInjectionTestExecutorFactory(injector: CodeInjector, registry: ExecutionRegistryConfigFile) :
    ExecutorFactory by TestExecutorFactory(injector, registry) {
    init {
        assertTrue((injector as TestServiceCodeInjector).ready, "Service bootstrap must complete before factory construction")
    }
}

class DefaultInjectionTestExecutorFactory(injector: CodeInjector, registry: ExecutionRegistryConfigFile) :
    ExecutorFactory by TestExecutorFactory(injector, registry) {
    init {
        assertSame(CodeInjector.Naive, injector)
    }
}

class RecordingTenantModuleInjectorFactory : TenantModuleInjectorFactory {
    val calls = mutableListOf<Pair<String, Class<*>?>>()

    override suspend fun bootstrap(
        tenantName: String,
        tenantBootstrapClass: Class<*>?
    ): CodeInjector {
        calls.add(tenantName to tenantBootstrapClass)
        return CodeInjector.Naive
    }
}

class TestBootstrapClass
