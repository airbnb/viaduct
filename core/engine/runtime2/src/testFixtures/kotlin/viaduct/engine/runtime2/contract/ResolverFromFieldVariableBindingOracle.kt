package viaduct.engine.runtime2.contract

import kotlin.test.assertEquals
import viaduct.engine.api.CheckerResultContext
import viaduct.engine.runtime2.correctresolution.CorrectnessResolverObserver
import viaduct.engine.runtime2.model.EngineInputData
import viaduct.engine.runtime2.model.EngineResult
import viaduct.engine.runtime2.model.EngineResultIsPending
import viaduct.engine.runtime2.model.ErrorEngineResult
import viaduct.engine.runtime2.model.ListEngineResult
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.PathComponent
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.VariableBinding
import viaduct.engine.runtime2.model.materializeCheckedValue
import viaduct.engine.runtime2.model.outputType
import viaduct.engine.runtime2.model.registry.FieldValueResolver
import viaduct.engine.runtime2.model.registry.InstantiatedFieldPathDefinition
import viaduct.engine.runtime2.model.registry.ProviderFragment
import viaduct.engine.runtime2.model.registry.VariableDefinition
import viaduct.engine.runtime2.model.toEngineInputListData
import viaduct.engine.runtime2.model.toEngineSimpleData
import viaduct.engine.runtime2.resolution.framework.SharedOperationContext
import viaduct.engine.runtime2.resolution.framework.findStoredKey
import viaduct.graphql.schema.ViaductSchema
import viaduct.utils.collections.BitVector

/**
 * Independently validates from-field variable bindings across every request-local Query root.
 *
 * An applied occurrence must have exactly all of its declared variable bindings and a passive occurrence
 * must have none.
 */
fun ObjectEngineResult.validateFromFieldVariableBindings(
    operation: SharedOperationContext<*>,
    appliedResolverOccurrences: Set<ResolverOccurrenceId>,
) {
    fun validateOccurrence(
        root: ObjectEngineResult,
        field: ViaductSchema.ObjectField,
        path: List<PathComponent>,
        containingObject: ObjectEngineResult?,
    ) {
        val resolver = operation.world.resolverRegistry.resolver(field)
        val definitions = resolver.fieldPathDefinitions(root = root, path = path)
        if (definitions.isEmpty()) return

        val occurrenceId = ResolverOccurrenceId.at(root, path)
        val requiredVariableBindingIds =
            definitions.mapTo(linkedSetOf()) { definition ->
                requireNotNull(definition.variable.instanceId)
            }
        val actualVariableBindingIds =
            requiredVariableBindingIds.filterTo(
                linkedSetOf(),
                operation.variableBindings::isBound,
            )
        when (appliedResolverOccurrences.contains(occurrenceId)) {
            true ->
                assertEquals(
                    requiredVariableBindingIds,
                    actualVariableBindingIds,
                    "Applied resolver occurrence $occurrenceId has incomplete from-field variable bindings",
                )
            false -> {
                assertEquals(
                    emptySet(),
                    actualVariableBindingIds,
                    "Passive resolver occurrence $occurrenceId unexpectedly has from-field variable bindings",
                )
                return
            }
        }

        definitions.forEach { definition ->
            val providerRoot =
                when (definition.providerFragment) {
                    ProviderFragment.OBJECT ->
                        containingObject
                            ?: error("Root-field-reference target unexpectedly has an object-field provider")
                    ProviderFragment.QUERY ->
                        operation.resolverObservations()
                            .queryFragmentResults(occurrenceId)
                            .single()
                }
            val sourceDefinition = resolver.declaredDependencies.variables.entries.single {
                it.key.variableName == definition.variable.variableName
            }.value as VariableDefinition.FromField
            val materializationSelections = when (definition.providerFragment) {
                ProviderFragment.OBJECT ->
                    resolver.declaredDependencies.instantiateObjectMaterializationSelections(occurrenceId)
                ProviderFragment.QUERY ->
                    resolver.declaredDependencies.instantiateQueryMaterializationSelections(occurrenceId)
            }
            val expected = providerRoot.readCompletedProvider(
                operation = operation,
                responsePath = sourceDefinition.responsePath,
                selections = materializationSelections,
            )
            assertEquals(
                expected,
                operation.variableBindings.getBinding(
                    requireNotNull(definition.variable.instanceId),
                ),
            )
        }
    }

    requestQueryRoots(operation).forEach { root ->
        root.forEachRegisteredResolverOccurrence(operation, operation.world.resolverRegistry) { cell ->
            validateOccurrence(root, cell.field, cell.occurrencePath, cell.containingObject)
        }
    }
    operation.resolverObservations().rootFieldReferenceInvocations().forEach { observation ->
        validateOccurrence(
            observation.invocationRoot,
            observation.invocationKey.field,
            observation.invocationPath,
            null,
        )
    }
}

fun FieldValueResolver.fieldPathDefinitions(
    root: ObjectEngineResult,
    path: List<PathComponent>,
): List<InstantiatedFieldPathDefinition> = declaredDependencies.instantiatedFieldPathVariableDefinitions(ResolverOccurrenceId.at(root, path))

private fun ObjectEngineResult.requestQueryRoots(operation: SharedOperationContext<*>): List<ObjectEngineResult> =
    buildList {
        add(this@requestQueryRoots)
        addAll(
            operation.resolverObservations()
                .allQueryFragmentResults()
                .values
                .flatten(),
        )
        addAll(
            (operation.resolutionObserver as? CorrectnessResolverObserver)
                ?.allCheckerQueryFragmentResults()
                ?.values
                ?.flatten()
                .orEmpty(),
        )
    }

private fun ObjectEngineResult.readCompletedProvider(
    operation: SharedOperationContext<*>,
    responsePath: List<String>,
    selections: MaterializeSelectionForest,
): VariableBinding {
    var current = this
    var localSelections = selections
    responsePath.forEachIndexed { index, responseKey ->
        // Collect the defining fragment independently of compiled provider-path conditions.
        val included = try {
            localSelections.filter { selection ->
                selection.responseKey == responseKey && current.type in selection.possibleTypes &&
                    selection.inclusionCondition.includeWith { variable ->
                        when (val variableBinding = operation.variableBindings.getBinding(requireNotNull(variable.instanceId))) {
                            VariableBinding.Error -> throw ProviderConditionFailure()
                            is VariableBinding.Input -> variableBinding.value as? Boolean ?: throw ProviderConditionFailure()
                        }
                    }
            }
        } catch (_: ProviderConditionFailure) {
            return VariableBinding.Error
        }
        if (included.isEmpty()) return VariableBinding.of(null)
        val selection = included.collect(current.type)[responseKey]
        val specialized = selection.key
        val key =
            current.findStoredKey(operation, specialized)
                ?: error("Completed provider key is absent from result: $specialized")
        // Resolver variables read their sources through access checks, so a denied source binds an error.
        val attempt = current.getCell(key).materializeCheckedValue(
            isFieldCheckerFinal = operation.world.resolverRegistry.isFieldCheckerFinal(key.field),
        ) { error -> error.isErrorForResolver(CheckerResultContext(selection.fieldDirectives)) }
        check(attempt !== EngineResultIsPending) { "Completed provider cell $key is still pending" }
        // Bazel's Kotlin needs this cast; the Gradle build's Kotlin infers it.
        @Suppress("USELESS_CAST")
        val value = attempt as EngineResult?
        if (value == null) return VariableBinding.of(null)
        if (value is ErrorEngineResult) return VariableBinding.Error
        if (index == responsePath.lastIndex) {
            return value.toVariableBinding(key.field.outputType)
        }
        current =
            value as? ObjectEngineResult
                ?: error("Completed provider path crossed a non-object at $key")
        localSelections = selection.subselections
    }
    error("Provider path must be nonempty")
}

private class ProviderConditionFailure : RuntimeException()

private fun SharedOperationContext<*>.resolverObservations(): CorrectnessResolverObserver =
    resolutionObserver as? CorrectnessResolverObserver
        ?: error("Resolver observations were not recorded for this operation")

private fun EngineResult.toVariableBinding(expectedType: ViaductSchema.TypeExpr<ViaductSchema.OutputTypeDef>): VariableBinding =
    when (this) {
        is ErrorEngineResult -> VariableBinding.Error
        is ListEngineResult -> toInputListVariableBinding()
        is ObjectEngineResult ->
            error("A from-field provider cannot terminate at an object")
        else ->
            VariableBinding.of(
                toEngineSimpleData(expectedType.baseTypeDef as ViaductSchema.SimpleTypeDef),
            )
    }

private fun ListEngineResult.toInputListVariableBinding(): VariableBinding {
    val baseType = typeExpr.baseTypeDef
    require(baseType is ViaductSchema.InputTypeDef)
    val values = mutableListOf<EngineInputData?>()
    indices.forEach { index ->
        val result = get(index).get()
        val variableBinding =
            if (result == null) {
                VariableBinding.of(null)
            } else {
                result.toVariableBinding(typeExpr)
            }
        when (variableBinding) {
            VariableBinding.Error -> return VariableBinding.Error
            is VariableBinding.Input -> values += variableBinding.value
        }
    }
    return VariableBinding.of(
        toEngineInputListData(
            expectedType = typeExpr.withNonNullListWrapper(baseType),
            value = values,
        ),
    )
}

private fun ViaductSchema.TypeExpr<*>.withNonNullListWrapper(baseType: ViaductSchema.InputTypeDef): ViaductSchema.TypeExpr<ViaductSchema.InputTypeDef> {
    val wrappers = BitVector(listDepth + 1)
    for (depth in 0 until listDepth) {
        if (nullableAtDepth(depth)) wrappers.set(depth + 1)
    }
    return ViaductSchema.TypeExpr(baseType, baseTypeNullable, wrappers)
}
