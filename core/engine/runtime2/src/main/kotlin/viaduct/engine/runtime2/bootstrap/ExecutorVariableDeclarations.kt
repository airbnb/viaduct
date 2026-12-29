package viaduct.engine.runtime2.bootstrap

import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.spi.FieldResolverExecutor
import viaduct.engine.api.spi.VariableFromFunctionDefinitions
import viaduct.engine.runtime.tenantloading.InvalidVariableException
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.ResolverTarget
import viaduct.engine.runtime2.model.engineObjectDataOf
import viaduct.engine.runtime2.model.registry.ProviderFragment
import viaduct.engine.runtime2.model.registry.ResolutionExecutionContext
import viaduct.engine.runtime2.model.registry.VariableDeclaration
import viaduct.engine.runtime2.model.registry.VariablesProviderFunction
import viaduct.engine.runtime2.model.registry.fromArgument
import viaduct.engine.runtime2.model.registry.usedVariables
import viaduct.engine.runtime2.resolution.currentVariablesProviderResolutionContext
import viaduct.engine.runtime2.schema.ParsedSpecFragment
import viaduct.engine.runtime2.schema.ViaductAndGJSchema
import viaduct.engine.runtime2.schema.canonicalizeProvidedVariables
import viaduct.engine.runtime2.schema.inferVariableTypes
import viaduct.graphql.schema.ViaductSchema

/** Compiles explicit executor declarations into canonical variable sources. */
internal class ExecutorVariableDeclarations(
    val declarations: Map<Arguments.Variable, VariableDeclaration>,
    val providerNames: Set<String>,
    val provider: VariablesProviderFunction?,
)

internal fun FieldResolverExecutor.compileVariableDeclarations(
    schema: ViaductAndGJSchema,
    field: ViaductSchema.ObjectField,
    objectFragment: ParsedSpecFragment?,
    queryFragment: ParsedSpecFragment?,
    context: EngineExecutionContext?,
    contextForInvocation: ((ResolutionExecutionContext) -> EngineExecutionContext)? = null,
): ExecutorVariableDeclarations {
    val coordinate = "${field.containingDef.name}.${field.name}"
    val templates = listOfNotNull(objectFragment, queryFragment)
        .flatMap { it.fragment.materializeSelections.usedVariables() }.toSet()
        .groupBy { it.variableName }
    require(
        templates.values.all { variables ->
            variables.size == 1 &&
                variables.single().isTemplate &&
                variables.single().target == ResolverTarget.FieldValueResolverTarget(field)
        }
    ) { "Required selections for $coordinate contain ambiguous or foreign variable templates" }

    val functionProvider = variablesFromFunctionProvider
    require(functionProvider == null || (context != null) != (contextForInvocation != null)) {
        "Function variable providers for $coordinate require exactly one execution-context source"
    }
    val names = listOf(
        argumentVariables.variableNames,
        objectFieldVariables.variableNames,
        queryFieldVariables.variableNames,
        functionProvider?.variableNames.orEmpty(),
    ).flatten()
    require(names.size == names.toSet().size) { "Duplicate variable declarations for $coordinate" }
    require(templates.keys.containsAll(names)) { "Unused variable declarations for $coordinate: ${names - templates.keys}" }
    require(names.containsAll(templates.keys)) {
        "Missing explicit variable declarations for $coordinate: ${templates.keys - names.toSet()}"
    }
    val declarations = linkedMapOf<Arguments.Variable, VariableDeclaration>()

    fun declare(
        name: String,
        compile: () -> VariableDeclaration
    ) {
        declarations[templates.getValue(name).single()] = try {
            compile()
        } catch (failure: IllegalArgumentException) {
            if (failure.message.orEmpty().contains("lossy type condition")) {
                throw InvalidVariableException(
                    field.containingDef.name to field.name,
                    name,
                    failure.message ?: "Invalid variable source",
                )
            }
            throw failure
        }
    }
    argumentVariables.variables.forEach { (name, path) ->
        declare(name) { schema.loweredSchema.fromArgument(field, path.split('.')) }
    }
    objectFieldVariables.variables.forEach { (name, path) ->
        declare(name) {
            compileFromField(
                schema = schema,
                parsed = requireNotNull(objectFragment) { "Object variable $name requires an object RSS" },
                responsePath = path.split('.'),
                providerFragment = ProviderFragment.OBJECT,
            )
        }
    }
    queryFieldVariables.variables.forEach { (name, path) ->
        declare(name) {
            compileFromField(
                schema = schema,
                parsed = requireNotNull(queryFragment) { "Query variable $name requires a Query RSS" },
                responsePath = path.split('.'),
                providerFragment = ProviderFragment.QUERY,
            )
        }
    }

    val providerNames = functionProvider?.variableNames.orEmpty()
    val providerTypes =
        if (functionProvider == null) {
            emptyMap()
        } else {
            schema.inferVariableTypes(listOfNotNull(objectSelectionSet?.selections, querySelectionSet?.selections))
        }

    suspend fun provideVariables(
        declaredProvider: VariableFromFunctionDefinitions,
        arguments: Arguments.Resolved,
        engineContext: EngineExecutionContext,
    ): Map<String, viaduct.engine.runtime2.model.EngineInputData?> {
        val values = declaredProvider.provideVariables(
            engineObjectDataOf(field.containingDef),
            arguments.fieldValues,
            engineContext,
        )
        check(values.keys == providerNames) {
            "Variables provider for $coordinate must return exactly its declared names"
        }
        return schema.canonicalizeProvidedVariables(values, providerTypes)
    }

    val provider: VariablesProviderFunction? = functionProvider?.let { declaredProvider ->
        { arguments ->
            provideVariables(
                declaredProvider,
                arguments,
                context
                    ?: requireNotNull(contextForInvocation)(
                        currentVariablesProviderResolutionContext(),
                    ),
            )
        }
    }
    return ExecutorVariableDeclarations(declarations, providerNames, provider)
}
