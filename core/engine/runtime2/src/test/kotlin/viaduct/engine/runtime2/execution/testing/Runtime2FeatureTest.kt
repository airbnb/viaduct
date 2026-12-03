@file:Suppress("DEPRECATION")

package viaduct.engine.runtime2.execution.testing

import graphql.ExecutionResult
import graphql.GraphQLContext
import graphql.schema.GraphQLInterfaceType
import graphql.schema.GraphQLList
import graphql.schema.GraphQLNonNull
import graphql.schema.GraphQLObjectType
import graphql.schema.GraphQLOutputType
import graphql.schema.GraphQLScalarType
import graphql.schema.GraphQLTypeUtil
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import viaduct.engine.EngineConfiguration
import viaduct.engine.api.Engine
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.EngineSchema
import viaduct.engine.api.NodeReference
import viaduct.engine.api.ResolvedEngineObjectData
import viaduct.engine.api.RootFieldReference
import viaduct.engine.api.instrumentation.resolver.ResolverInstrumentationContext
import viaduct.engine.api.mocks.EngineTestModule
import viaduct.engine.api.mocks.FeatureTest
import viaduct.engine.api.mocks.MockFieldUnbatchedResolverExecutor
import viaduct.engine.api.mocks.MockNodeUnbatchedResolverExecutor
import viaduct.engine.api.mocks.MockTenantModuleBootstrapper
import viaduct.engine.api.mocks.runStandardViaductFeatureTest
import viaduct.engine.api.spi.FieldResolverExecutor
import viaduct.engine.api.spi.NodeResolverExecutor
import viaduct.engine.runtime.tenantloading.InvalidVariableException
import viaduct.engine.runtime.tenantloading.RequiredSelectionsAreInvalid
import viaduct.engine.runtime.tenantloading.RequiredSelectionsCycleException
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.conformsToScalarOutput
import viaduct.engine.runtime2.model.runtime2SchemaTypeOrNull
import viaduct.engine.runtime2.model.toScalarInput
import viaduct.graphql.utils.DefaultSchemaFactory.DefaultDirective
import viaduct.service.runtime.StandardViaduct

/** GraphQL feature-test surface backed by engine2 through production [StandardViaduct] wiring. */
class Runtime2FeatureTest internal constructor(
    private val delegate: FeatureTest,
) {
    fun runQuery(
        query: String,
        variables: Map<String, Any?> = emptyMap(),
    ): ExecutionResult = delegate.runQuery(query, variables)

    fun runQueryWithTimeout(
        query: String,
        variables: Map<String, Any?> = emptyMap(),
        timeoutMillis: Long = 1_000,
    ): ExecutionResult = delegate.runQueryWithin(query, variables, timeoutMillis)

    val engine: Engine get() = delegate.engine

    fun ExecutionResult.assertJson(expectedJson: String): Unit = with(delegate) { assertJson(expectedJson) }
}

/**
 * Runs engine2 through [StandardViaduct] against this in-memory engine module.
 *
 * This follows the old engine's production-derived feature harness by bootstrapping module configs,
 * dispatchers, data loaders, and checkers. Unlike that harness, requests enter through the service
 * API so feature tests also cover engine selection and the rest of [StandardViaduct]'s execution
 * boundary.
 */
fun EngineTestModule.runRuntime2FeatureTest(
    withoutDefaultQueryNodeResolvers: Boolean = false,
    schema: EngineSchema? = null,
    engineConfig: EngineConfiguration? = null,
    block: Runtime2FeatureTest.() -> Unit,
) {
    val suppliedFieldExecutors = fieldResolverExecutors.toList()
    val suppliedFieldCoordinates = suppliedFieldExecutors.mapTo(mutableSetOf()) { it.first }
    val defaultQueryNodeResolversDisabled =
        withoutDefaultQueryNodeResolvers ||
            suppliedFieldCoordinates.any { (typeName, fieldName) ->
                typeName == "Query" && fieldName in setOf("node", "nodes")
            }
    val missingQueryExecutors =
        fullSchema.schema.queryType.fieldDefinitions
            .filter { ("Query" to it.name) !in suppliedFieldCoordinates }
            .filterNot { field ->
                !defaultQueryNodeResolversDisabled &&
                    (
                        field.name in setOf("node", "nodes") ||
                            (GraphQLTypeUtil.unwrapAll(field.type) as? GraphQLObjectType)
                                ?.hasAppliedDirective(DefaultDirective.NAMESPACE_TYPE.directiveName) == true
                    )
            }
            .map { field ->
                ("Query" to field.name) to
                    MockFieldUnbatchedResolverExecutor(
                        resolverId = "runtime2-feature-test-default:Query.${field.name}",
                        unbatchedResolveFn = { _, _, _, _, _ -> fixtureDefaultValue(field.type) },
                    )
            }
    val suppliedNodeExecutors = nodeResolverExecutors.toList()
    val missingNodeExecutors =
        if (suppliedNodeExecutors.isEmpty()) {
            emptyList()
        } else {
            val suppliedTypes = suppliedNodeExecutors.mapTo(mutableSetOf()) { it.first }
            val nodeType = fullSchema.schema.getType("Node") as? GraphQLInterfaceType
            nodeType
                ?.let(fullSchema.schema::getImplementations)
                .orEmpty()
                .filter { it.name !in suppliedTypes }
                .map { type ->
                    type.name to
                        MockNodeUnbatchedResolverExecutor(typeName = type.name) { _, _, _ ->
                            ResolvedEngineObjectData(type, emptyMap())
                        }
                }
        }
    val rejectedScalarOutputs = ConcurrentLinkedQueue<String>()
    val adaptedModule =
        EngineTestModule(
            fullSchema = fullSchema,
            fieldResolverExecutors = (suppliedFieldExecutors + missingQueryExecutors).map { (coordinate, executor) ->
                coordinate to fixtureFieldExecutor(coordinate, executor, rejectedScalarOutputs)
            },
            nodeResolverExecutors = (suppliedNodeExecutors + missingNodeExecutors).map { (typeName, executor) ->
                typeName to fixtureNodeExecutor(typeName, executor, rejectedScalarOutputs)
            },
            checkerExecutors = checkerExecutors,
            typeCheckerExecutors = typeCheckerExecutors,
        )
    try {
        adaptedModule.runStandardViaductFeatureTest(
            engine2Enabled = true,
            withoutDefaultQueryNodeResolvers = defaultQueryNodeResolversDisabled,
            schema = schema,
            engineConfig = engineConfig,
        ) {
            var blockFailure: Throwable? = null
            try {
                Runtime2FeatureTest(this).block()
            } catch (failure: Throwable) {
                blockFailure = failure
                throw failure
            } finally {
                assertNoRejectedScalarOutputs(rejectedScalarOutputs, blockFailure)
            }
        }
    } catch (failure: RequiredSelectionsAreInvalid) {
        throw IllegalArgumentException("Invalid GraphQL fragment: ${failure.message}", failure)
    } catch (failure: InvalidVariableException) {
        throw failure.asFeatureTestFailure()
    } catch (failure: RequiredSelectionsCycleException) {
        throw IllegalArgumentException("Resolver object fragments contain a demand cycle", failure)
    }
}

/** Preserves the source feature harness's public validation vocabulary. */
private fun InvalidVariableException.asFeatureTestFailure(): IllegalArgumentException {
    val compatibleMessage =
        when {
            reason.startsWith("Types not compatible") -> {
                val path = reason.substringAfter(" at location [").substringBefore(']')
                "Variable $variableName object provider path $path is incompatible with one of its argument locations"
            }

            reason.contains("must terminate on a scalar or enum type") -> {
                val path = reason.substringAfter("Path [").substringBefore(']')
                "from-field path $path must terminate at a scalar or enum"
            }

            else -> message
        }
    return IllegalArgumentException(compatibleMessage, this)
}

private fun assertNoRejectedScalarOutputs(
    rejected: Collection<String>,
    cause: Throwable?,
) {
    if (rejected.isNotEmpty()) {
        throw AssertionError("Fixture resolvers must return canonical scalar values: ${rejected.joinToString("; ")}", cause)
    }
}

private fun fixtureDefaultValue(type: GraphQLOutputType): Any? =
    when (type) {
        is GraphQLNonNull -> fixtureDefaultValue(type.wrappedType as GraphQLOutputType)
        is GraphQLList -> emptyList<Any?>()
        else -> null
    }

fun MockTenantModuleBootstrapper.runRuntime2FeatureTest(
    withoutDefaultQueryNodeResolvers: Boolean = false,
    schema: EngineSchema? = null,
    engineConfig: EngineConfiguration? = null,
    block: Runtime2FeatureTest.() -> Unit,
) {
    EngineTestModule(
        fullSchema = fullSchema,
        fieldResolverExecutors = fieldResolverExecutors,
        nodeResolverExecutors = nodeResolverExecutors,
        checkerExecutors = checkerExecutors,
        typeCheckerExecutors = typeCheckerExecutors,
    ).runRuntime2FeatureTest(
        withoutDefaultQueryNodeResolvers = withoutDefaultQueryNodeResolvers,
        schema = schema,
        engineConfig = engineConfig,
        block = block,
    )
}

internal fun EngineTestModule.fixtureFieldExecutor(
    coordinate: Pair<String, String>,
    executor: FieldResolverExecutor,
    rejectedScalarOutputs: MutableCollection<String> = mutableListOf(),
): FieldResolverExecutor =
    object : FieldResolverExecutor by executor {
        override suspend fun batchResolve(
            selectors: List<FieldResolverExecutor.Selector>,
            context: EngineExecutionContext,
            instrumentationContext: ResolverInstrumentationContext?,
        ): Map<FieldResolverExecutor.Selector, Result<Any?>> {
            val type = fullSchema.schema.getObjectType(coordinate.first).getFieldDefinition(coordinate.second).type
            val resolver = "${coordinate.first}.${coordinate.second}"
            return executor.batchResolve(selectors, context, instrumentationContext).mapValues { (_, result) ->
                result.map { fixtureOutput(type, it, resolver, rejectedScalarOutputs) }
            }
        }
    }

internal fun EngineTestModule.fixtureNodeExecutor(
    typeName: String,
    executor: NodeResolverExecutor,
    rejectedScalarOutputs: MutableCollection<String> = mutableListOf(),
): NodeResolverExecutor =
    object : NodeResolverExecutor by executor {
        override suspend fun resolve(
            selectors: List<NodeResolverExecutor.Selector>,
            context: EngineExecutionContext,
            instrumentationContext: ResolverInstrumentationContext?,
        ): Map<NodeResolverExecutor.Selector, Result<EngineObjectData>> =
            executor.resolve(selectors, context, instrumentationContext).mapValues { (selector, result) ->
                result.map { output ->
                    val type = requireNotNull(fullSchema.schema.getObjectType(typeName))
                    val prepared = fixtureOutput(type, output, "$typeName node", rejectedScalarOutputs) as EngineObjectData
                    if (prepared !is EngineObjectData.Sync || prepared is RootFieldReference || prepared.runtime2SchemaTypeOrNull != null) {
                        prepared
                    } else {
                        val fields = prepared.getSelections().associateWith(prepared::get).toMutableMap()
                        val demanded = if (executor.isSelective) selector.selections.selections().map { it.fieldName }.toSet() else null
                        type.fieldDefinitions.forEach { field ->
                            if (field.name !in fields && field.type !is GraphQLNonNull &&
                                (demanded == null || field.name in demanded) &&
                                fieldResolverExecutors.none { it.first == (typeName to field.name) }
                            ) {
                                fields[field.name] = null
                            }
                        }
                        ResolvedEngineObjectData(type, fields)
                    }
                }
            }
    }

private val convertibleScalars = setOf("String", "Boolean", "Date", "DateTime")

private fun fixtureOutput(
    expectedType: GraphQLOutputType,
    value: Any?,
    resolver: String,
    rejectedScalarOutputs: MutableCollection<String>,
): Any? {
    if (value is RootFieldReference || value is NodeReference || value is EngineErrorData) return value
    if (value is EngineObjectData.Sync && value.runtime2SchemaTypeOrNull != null) return value
    if (expectedType is GraphQLNonNull) {
        return fixtureOutput(expectedType.wrappedType as GraphQLOutputType, value, resolver, rejectedScalarOutputs)
    }
    if (expectedType is GraphQLList && value is List<*>) {
        return value.map { fixtureOutput(expectedType.wrappedType as GraphQLOutputType, it, resolver, rejectedScalarOutputs) }
    }
    if (expectedType is GraphQLScalarType) {
        return value?.let {
            if (it.conformsToScalarOutput(expectedType.name)) {
                it
            } else if (expectedType.name !in convertibleScalars) {
                val rejection = "$resolver returned ${it.javaClass.name} $it for GraphQL ${expectedType.name}"
                rejectedScalarOutputs += rejection
                throw IllegalArgumentException(rejection)
            } else {
                val input = if (expectedType.name == "DateTime") {
                    it
                } else {
                    requireNotNull(expectedType.coercing.serialize(it, GraphQLContext.getDefault(), Locale.getDefault()))
                }
                requireNotNull(
                    expectedType.coercing.parseValue(input, GraphQLContext.getDefault(), Locale.getDefault()),
                ).toScalarInput(expectedType.name)
            }
        }
    }
    val type = (expectedType as? GraphQLObjectType) ?: (value as? EngineObjectData.Sync)?.type ?: return value
    val fields = when (value) {
        is EngineObjectData.Sync -> value.getSelections().associateWith(value::get)
        is Map<*, *> -> {
            require(value.keys.all { it is String }) {
                "Runtime2 requires string keys in map object executor outputs"
            }
            value.entries.associate { (key, entry) -> key as String to entry }
        }
        else -> return value
    }.mapValues { (name, entry) ->
        type.getFieldDefinition(name)?.let { fixtureOutput(it.type, entry, resolver, rejectedScalarOutputs) } ?: entry
    }.toMutableMap()
    if (type.interfaces.any { it.name == "Node" } && "id" !in fields) {
        fields["id"] = "__runtime2_inline_node__"
    }
    return ResolvedEngineObjectData(type, fields)
}
