@file:Suppress("ForbiddenImport")

package viaduct.engine.runtime.tenantloading

import graphql.schema.GraphQLObjectType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory.getLogger
import viaduct.engine.api.Coordinate
import viaduct.engine.api.EngineSchema
import viaduct.engine.api.bootstrap.executionregistry.ModuleConfigSource
import viaduct.engine.api.instrumentation.resolver.ViaductResolverInstrumentation
import viaduct.engine.api.spi.CheckerExecutor
import viaduct.engine.api.spi.CheckerExecutorFactory
import viaduct.engine.api.spi.FieldResolverExecutor
import viaduct.engine.api.spi.NodeResolverExecutor
import viaduct.engine.api.spi.ProxyResolverFactory
import viaduct.engine.api.spi.TenantModuleException
import viaduct.engine.runtime.CheckerDispatcher
import viaduct.engine.runtime.CheckerDispatcherImpl
import viaduct.engine.runtime.DispatcherRegistry
import viaduct.engine.runtime.FieldResolverDispatcher
import viaduct.engine.runtime.FieldResolverDispatcherImpl
import viaduct.engine.runtime.NodeResolverDispatcher
import viaduct.engine.runtime.NodeResolverDispatcherImpl
import viaduct.engine.runtime.instrumentation.resolver.InstrumentedCheckerDispatcher
import viaduct.engine.runtime.instrumentation.resolver.InstrumentedNodeResolverDispatcher
import viaduct.engine.runtime.validation.Validator
import viaduct.service.api.spi.FlagManager
import viaduct.service.api.spi.NaiveTenantModuleInjectorFactory
import viaduct.service.api.spi.TenantModuleInjectorFactory

/** Builds a validated [DispatcherRegistry] from tenant module contributions. */
interface DispatcherRegistryFactory {
    /** Creates and returns a validated [DispatcherRegistry]. */
    fun create(schema: EngineSchema): DispatcherRegistry
}

/** Shared implementation of the [DispatcherRegistry] assembly algorithm. */
abstract class AbstractDispatcherRegistryFactory(
    private val validator: Validator<ExecutorValidatorContext>,
    private val checkerExecutorFactory: CheckerExecutorFactory,
    private val resolverInstrumentation: ViaductResolverInstrumentation = ViaductResolverInstrumentation.DEFAULT,
    private val proxyResolverFactory: ProxyResolverFactory = ProxyResolverFactory.NO_OP,
    private val missingResolverValidator: Validator<MissingResolverValidationCtx> = Validator.Unvalidated,
    private val flagManager: FlagManager = FlagManager.Default,
) : DispatcherRegistryFactory {
    companion object {
        private fun log() = getLogger(this::class.java.name.substringBefore("\$Companion"))
    }

    /** Runs on [Dispatchers.Default] inside a `runBlocking` scope during [create]. */
    protected abstract suspend fun moduleResolvers(): List<ModuleResolvers>

    protected open suspend fun builtinModuleResolvers(): List<ModuleResolvers> = emptyList()

    final override fun create(schema: EngineSchema): DispatcherRegistry {
        val fieldResolverDispatchers = mutableMapOf<Coordinate, FieldResolverDispatcher>()
        val nodeResolverDispatchers = mutableMapOf<String, NodeResolverDispatcher>()
        val fieldCheckerDispatchers = mutableMapOf<Coordinate, CheckerDispatcher>()
        val typeCheckerDispatchers = mutableMapOf<String, CheckerDispatcher>()

        // Create a collection of executors for validation purpose
        val fieldResolverExecutorsToValidate = mutableMapOf<Coordinate, FieldResolverExecutor>()
        val nodeResolverExecutorsToValidate = mutableMapOf<String, NodeResolverExecutor>()
        val fieldCheckerExecutorsToValidate = mutableMapOf<Coordinate, CheckerExecutor>()
        val typeCheckerExecutorsToValidate = mutableMapOf<String, CheckerExecutor>()
        val fieldResolverOrigins = mutableMapOf<Coordinate, String>()
        val nodeResolverOrigins = mutableMapOf<String, String>()

        val moduleResolvers = runBlocking(Dispatchers.Default) {
            moduleResolvers().map { it to false } + builtinModuleResolvers().map { it to true }
        }

        for ((module, builtin) in moduleResolvers) {
            val (moduleFieldResolverExecutors, moduleNodeResolverExecutors) = try {
                Pair(module.fieldResolverExecutors(schema), module.nodeResolverExecutors(schema))
            } catch (e: TenantModuleException) {
                log().warn("Could not bootstrap $module", e)
                continue // still concatenate everything else, just skipping one module
            }

            var moduleContributesExecutors = false
            for ((fieldCoord, executor) in moduleFieldResolverExecutors) {
                recordResolverOrigin(
                    origins = fieldResolverOrigins,
                    key = fieldCoord,
                    description = "field resolver for ${fieldCoord.first}.${fieldCoord.second}",
                    origin = "$module [${executor.metadata.name}]",
                    builtin = builtin,
                )
                val finalExecutor = proxyResolverFactory.proxyField(executor) ?: executor
                fieldResolverDispatchers[fieldCoord] = FieldResolverDispatcherImpl(finalExecutor)
                // The proxy executor is validated because the engine uses the proxy's RSS and type
                // contract at runtime. Validating the original would check RSS that is no longer
                // in effect when a proxy overrides it.
                fieldResolverExecutorsToValidate[fieldCoord] = finalExecutor
                moduleContributesExecutors = true
            }
            for ((typeName, executor) in moduleNodeResolverExecutors) {
                recordResolverOrigin(
                    origins = nodeResolverOrigins,
                    key = typeName,
                    description = "node resolver for $typeName",
                    origin = "$module [${executor.metadata.name}]",
                    builtin = builtin,
                )
                val finalExecutor = proxyResolverFactory.proxyNode(executor) ?: executor
                nodeResolverDispatchers[typeName] = InstrumentedNodeResolverDispatcher(
                    NodeResolverDispatcherImpl(finalExecutor),
                    resolverInstrumentation,
                )
                // Same reasoning as field executors above: the proxy is validated.
                nodeResolverExecutorsToValidate[typeName] = finalExecutor
                moduleContributesExecutors = true
            }
            if (!moduleContributesExecutors) {
                log().warn("Bootstrapping $module did not contribute any executors")
            }
        }

        // Register access checkers
        schema.schema.allTypesAsList.forEach typeLoop@{ type ->
            // Only register checkers for object types (skip types starting with "__" which are reserved by GraphQL)
            if (type is GraphQLObjectType && !type.name.startsWith("__")) {
                val typeName = type.name
                type.fields.forEach fieldLoop@{ field ->
                    // skip fields starting with "__" which are reserved by GraphQL
                    if (field.name.startsWith("__")) {
                        return@fieldLoop
                    }
                    checkerExecutorFactory.checkerExecutorForField(schema, typeName, field.name)?.let {
                        val fieldCoord = typeName to field.name
                        fieldCheckerDispatchers[fieldCoord] =
                            InstrumentedCheckerDispatcher(
                                CheckerDispatcherImpl(
                                    checkerExecutor = it,
                                    objectTypeName = typeName,
                                    queryTypeName = schema.schema.queryType.name,
                                    checkerType = CheckerExecutor.CheckerType.FIELD,
                                ),
                                resolverInstrumentation,
                            )
                        fieldCheckerExecutorsToValidate[fieldCoord] = it
                    }
                }
                checkerExecutorFactory.checkerExecutorForType(schema, typeName)?.let {
                    typeCheckerDispatchers[typeName] =
                        InstrumentedCheckerDispatcher(
                            CheckerDispatcherImpl(
                                checkerExecutor = it,
                                objectTypeName = typeName,
                                queryTypeName = schema.schema.queryType.name,
                                checkerType = CheckerExecutor.CheckerType.TYPE,
                            ),
                            resolverInstrumentation,
                        )
                    typeCheckerExecutorsToValidate[typeName] = it
                }
            }
        }
        val dispatcherRegistry = DispatcherRegistry.Impl(fieldResolverDispatchers.toMap(), nodeResolverDispatchers.toMap(), fieldCheckerDispatchers.toMap(), typeCheckerDispatchers.toMap())

        validator.validate(
            ExecutorValidatorContext(
                fieldResolverExecutorsToValidate,
                nodeResolverExecutorsToValidate,
                fieldCheckerExecutorsToValidate,
                typeCheckerExecutorsToValidate,
                dispatcherRegistry, // need requiredSelectionSetRegistry on dispatcherRegistry for validation
            )
        )

        missingResolverValidator.validate(MissingResolverValidationCtx(dispatcherRegistry))

        return dispatcherRegistry
    }

    private fun <K> recordResolverOrigin(
        origins: MutableMap<K, String>,
        key: K,
        description: String,
        origin: String,
        builtin: Boolean,
    ) {
        val previous = origins.putIfAbsent(key, origin)
        require(previous == null) {
            if (builtin) {
                "Cannot replace built-in $description: registration from $previous conflicts with built-in registration from $origin."
            } else {
                "Duplicate $description: registrations from $previous and $origin."
            }
        }
    }
}

/**
 * Assembles a [DispatcherRegistry] from file-based tenant module configs.
 *
 * [moduleConfigSources] (resource-backed tenant modules) are bootstrapped in-place via
 * [ModuleConfigBootstrapper] using [tenantModuleInjectorFactory].
 *
 * Generated built-in resolvers (`Query.node`/`Query.nodes` and `@namespaceType`) are supplied via
 * [builtinModuleConfigSourcesProvider]. Collisions with tenant registrations are rejected with a
 * built-in replacement diagnostic. Because built-in
 * executor factories are schema-independent and ignore both the code injector and the GRT prefix,
 * they are bootstrapped in their own pass with a [NaiveTenantModuleInjectorFactory]; this also holds
 * the service-supplied [tenantModuleInjectorFactory]'s `onBootstrapComplete` contract to a single
 * invocation.
 *
 * [builtinModuleConfigSourcesProvider] is a provider rather than a precomputed list so that
 * schema-derived generation (which can throw for an invalid schema, e.g. a wrapped `@namespaceType`
 * field) runs inside [create], keeping such failures within the startup error boundary that
 * `StandardViaduct` unwraps into a friendly build error.
 */
class StandardDispatcherRegistryFactory(
    private val moduleConfigSources: List<ModuleConfigSource>,
    private val tenantModuleInjectorFactory: TenantModuleInjectorFactory?,
    validator: Validator<ExecutorValidatorContext>,
    checkerExecutorFactory: CheckerExecutorFactory,
    private val builtinModuleConfigSourcesProvider: () -> List<ModuleConfigSource> = { emptyList() },
    private val grtPackagePrefix: String? = null,
    resolverInstrumentation: ViaductResolverInstrumentation = ViaductResolverInstrumentation.DEFAULT,
    proxyResolverFactory: ProxyResolverFactory = ProxyResolverFactory.NO_OP,
    missingResolverValidator: Validator<MissingResolverValidationCtx> = Validator.Unvalidated,
    flagManager: FlagManager = FlagManager.Default,
) : AbstractDispatcherRegistryFactory(
        validator = validator,
        checkerExecutorFactory = checkerExecutorFactory,
        resolverInstrumentation = resolverInstrumentation,
        proxyResolverFactory = proxyResolverFactory,
        missingResolverValidator = missingResolverValidator,
        flagManager = flagManager,
    ) {
    override suspend fun moduleResolvers(): List<ModuleResolvers> =
        ModuleConfigBootstrapper(
            tenantModuleInjectorFactory = tenantModuleInjectorFactory,
            grtPackagePrefix = grtPackagePrefix,
        ).bootstrap(moduleConfigSources)

    override suspend fun builtinModuleResolvers(): List<ModuleResolvers> =
        ModuleConfigBootstrapper(
            tenantModuleInjectorFactory = NaiveTenantModuleInjectorFactory,
            grtPackagePrefix = grtPackagePrefix,
        ).bootstrap(builtinModuleConfigSourcesProvider())
}
