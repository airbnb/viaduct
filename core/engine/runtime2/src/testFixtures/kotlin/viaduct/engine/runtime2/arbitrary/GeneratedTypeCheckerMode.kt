package viaduct.engine.runtime2.arbitrary

import viaduct.engine.api.CheckerResult
import viaduct.engine.api.CheckerResultContext
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.ResolverTarget
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.materializeSelectionForestOf
import viaduct.engine.runtime2.model.objectKey
import viaduct.engine.runtime2.model.registry.ProviderFragment
import viaduct.engine.runtime2.model.registry.ResolverFragmentTemplates
import viaduct.engine.runtime2.model.registry.TypeCheckerResolver
import viaduct.engine.runtime2.model.registry.VariableDefinition
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.testing.fragmentFrom
import viaduct.engine.runtime2.model.usedVariables
import viaduct.engine.runtime2.schema.ViaductAndGJSchema
import viaduct.engine.runtime2.schema.lowering.isSyntheticName
import viaduct.graphql.schema.ViaductSchema

/** Execution-profile input; ordinary generated worlds remain type-checker free. */
enum class GeneratedTypeCheckerMode(val runtimeVariables: Boolean = false) {
    NONE,
    SUCCESS,
    DENIAL,
    MIXED,
    RUNTIME_SUCCESS(true),
    RUNTIME_DENIAL(true),
    RUNTIME_MIXED(true),
}

/**
 * Grounded type checks may demand scalar value resolvers on either root. A resolver is eligible
 * only when every type reached by its transitive checked inputs precedes the checked type by name.
 * Combined with the generator's field dependency DAG, this orders the added type/value edges too.
 * Fragment roots are local field demand, not type demand; composite-valued selections are type
 * demand even when their child forest is empty. Field checkers reuse the same resolver fragments.
 */
internal fun ArbitraryRegistry.generatedTypeCheckers(
    schema: ViaductAndGJSchema,
    mode: GeneratedTypeCheckerMode,
    validateInputs: Boolean = true,
): Map<ViaductSchema.Object, TypeCheckerResolver> {
    if (mode == GeneratedTypeCheckerMode.NONE) return emptyMap()
    val query = schema.loweredSchema.requireQueryTypeDef()
    val dependencies = TypeCheckerResolverDependencies(this, schema)
    return schema.loweredSchema.types.values.filterIsInstance<ViaductSchema.Object>()
        .filter { it != query && !it.name.startsWith("__") }
        .sortedBy { it.name }
        .associateWith { type ->
            val passiveFields = type.fields.filter { field ->
                field.args.isEmpty() && field.type.baseTypeDef is ViaductSchema.SimpleTypeDef &&
                    !isSyntheticName(field.name) && !field.name.startsWith("__") &&
                    FieldCoordinate(type.name, field.name) !in fieldResolverCoordinates
            }.sortedBy { it.name }.take(2)

            fun activeFields(owner: ViaductSchema.Object): List<ViaductSchema.ObjectField> =
                owner.fields.filter { field ->
                    field.args.isEmpty() && field.type.baseTypeDef is ViaductSchema.SimpleTypeDef &&
                        FieldCoordinate(owner.name, field.name) in fieldResolverCoordinates &&
                        dependencies.checkedTypes(FieldCoordinate(owner.name, field.name)).all { it < type.name }
                }.sortedBy { it.name }.take(2)
            val objectInput = "kind: __typename " +
                (passiveFields + activeFields(type)).mapIndexed { index, field -> "raw$index: ${field.name}" }.joinToString(" ")
            val queryInput = "rootKind: __typename " +
                activeFields(query).mapIndexed { index, field -> "query$index: ${field.name}" }.joinToString(" ")
            val pair = ResolverFragmentTemplates(
                schema.fragmentFrom("fragment Input on ${type.name} { $objectInput }").materializeSelections,
                schema.fragmentFrom("fragment Input on Query { $queryInput }").materializeSelections,
            )
            // Reuse sampled fragment/provider plans, just as field checkers do, but give every
            // variable the type-checker target. No field argument tuple belongs to this owner.
            val runtimePairs = if (mode.runtimeVariables) {
                parentFreeFieldResolverCoordinates.filter { coordinate ->
                    val providers = variableProviders.filter { it.owner == coordinate }
                    coordinate.typeName == type.name && providers.isNotEmpty() &&
                        providers.none { it is FromArgumentVariableProviderPlan } &&
                        dependencies.checkedTypes(coordinate).all { it < type.name }
                }.sortedByDescending { coordinate ->
                    // Callback-only plans are plentiful; retain rarer path-bearing sampled plans.
                    variableProviders.count { it.owner == coordinate && it is FromFieldVariableProviderPlan }
                }.take(2).map { coordinate -> runtimeTypeCheckerPair(schema, type, coordinate) }
            } else {
                emptyList()
            }
            val pairs = listOf(pair) + runtimePairs
            val result =
                when (mode) {
                    GeneratedTypeCheckerMode.SUCCESS, GeneratedTypeCheckerMode.RUNTIME_SUCCESS -> CheckerResult.Success
                    GeneratedTypeCheckerMode.DENIAL, GeneratedTypeCheckerMode.RUNTIME_DENIAL -> GeneratedTypeCheckerDenial
                    GeneratedTypeCheckerMode.MIXED, GeneratedTypeCheckerMode.RUNTIME_MIXED ->
                        if (type.name.hashCode() % 2 == 0) CheckerResult.Success else GeneratedTypeCheckerDenial
                    GeneratedTypeCheckerMode.NONE -> error("No generated type checker was requested")
                }
            TypeCheckerResolver.of(
                type,
                query,
                buildMap {
                    pairs.forEachIndexed { index, templates ->
                        put(if (index == 0) "left" else "left$index", templates)
                        put(if (index == 0) "right" else "right$index", templates)
                    }
                    put("empty", ResolverFragmentTemplates(materializeSelectionForestOf(), materializeSelectionForestOf()))
                },
            ) { inputs, _ ->
                if (!validateInputs) return@of result
                val left = inputs.getValue("left")
                check(left.objectValue.get("kind") == type.name)
                check(left.queryValue.get("rootKind") == "Query")
                pairs.indices.forEach { index ->
                    val first = inputs.getValue(if (index == 0) "left" else "left$index")
                    val second = inputs.getValue(if (index == 0) "right" else "right$index")
                    check(first.objectValue.resolutionFingerprint() == second.objectValue.resolutionFingerprint())
                    check(first.queryValue.resolutionFingerprint() == second.queryValue.resolutionFingerprint())
                }
                result
            }
        }
}

private fun ArbitraryRegistry.runtimeTypeCheckerPair(
    schema: ViaductAndGJSchema,
    type: ViaductSchema.Object,
    coordinate: FieldCoordinate,
): ResolverFragmentTemplates {
    val field = schema.loweredSchema.requireObjectField(coordinate.typeName, coordinate.fieldName)
    val target = ResolverTarget.TypeCheckerTarget(type)
    val objectInput = objectFragments.getValue(coordinate).materialize(schema, field, target).materializeSelections
    val queryInput = queryFragments.getValue(coordinate).materialize(schema, field, target).materializeSelections
    check(objectInput.selectsNoParentField() && queryInput.selectsNoParentField()) {
        "Generated type checker on ${type.name} reuses $coordinate, which selects a @parent field"
    }
    val usedNames = (SelectionForestFactory().constructionSelections(objectInput).usedVariables() + SelectionForestFactory().constructionSelections(queryInput).usedVariables())
        .mapTo(linkedSetOf(), Arguments.Variable::variableName)
    val providers = variableProviders.filter { it.owner == coordinate && it.variableName in usedNames }
    val variables = providers.associate { provider ->
        val definition = when (provider) {
            is FromProviderVariableProviderPlan -> VariableDefinition.FromProvider
            is FromArgumentVariableProviderPlan -> error("Type checkers have no field arguments")
            is FromFieldVariableProviderPlan -> {
                var selections: MaterializeSelectionForest = if (provider.providerFragment == ProviderFragment.OBJECT) objectInput else queryInput
                val path = provider.responsePath().map { responseKey ->
                    val selected = selections.filter { it.responseKey == responseKey }
                    val keys = mutableListOf<viaduct.engine.runtime2.model.ObjectEngineResult.Key>()
                    selected.forEach { keys += it.key }
                    val key = keys.first()
                    check(selected.all { it.key == key })
                    selections = selected.flatMap { it.subselections }
                    key
                }
                VariableDefinition.FromField.of(provider.providerFragment, path, provider.responsePath())
            }
        }
        Arguments.Variable.of(target, provider.variableName) to definition
    }
    val providerPlans = providers.filterIsInstance<FromProviderVariableProviderPlan>()
    return ResolverFragmentTemplates(
        objectFragmentTemplate = objectInput,
        queryFragmentTemplate = queryInput,
        variables = variables,
        variablesProvider = if (providerPlans.isEmpty()) {
            null
        } else {
            { arguments ->
                // Type-checker callbacks receive the empty tuple, never the sampled field's arguments.
                providerPlans.associate { it.variableName to it.value(arguments, field) }
            }
        },
    )
}

private object GeneratedTypeCheckerDenial : CheckerResult.Error {
    override val error = IllegalStateException("generated type checker denial")

    override fun isErrorForResolver(ctx: CheckerResultContext): Boolean = true

    override fun combine(fieldResult: CheckerResult.Error): CheckerResult.Error = this
}

/** Conservative transitive type demand, independent of query selection and execution witnesses. */
private class TypeCheckerResolverDependencies(
    private val registry: ArbitraryRegistry,
    private val schema: ViaductAndGJSchema,
) {
    private val cache = mutableMapOf<FieldCoordinate, Set<String>>()
    private val visiting = mutableSetOf<FieldCoordinate>()

    fun checkedTypes(coordinate: FieldCoordinate): Set<String> {
        cache[coordinate]?.let { return it }
        check(visiting.add(coordinate)) { "Generated resolver dependency cycle at $coordinate" }
        val field = schema.loweredSchema.requireObjectField(coordinate.typeName, coordinate.fieldName)
        val types = linkedSetOf<String>()

        fun collect(forest: SelectionForest) {
            forest.forEach { selection ->
                selection.possibleTypes.forEach { owner ->
                    val selected = selection.objectKey(owner).field
                    (selected.type.baseTypeDef as? ViaductSchema.CompositeTypeDef)?.possibleObjectTypes
                        ?.mapTo(types) { it.name }
                    val dependency = FieldCoordinate(owner.name, selected.name)
                    if (dependency in registry.fieldResolverCoordinates) types += checkedTypes(dependency)
                }
                collect(selection.subselections)
            }
        }
        collect(registry.objectFragments.getValue(coordinate).materialize(schema, field).subselections)
        collect(registry.queryFragments.getValue(coordinate).materialize(schema, field).subselections)
        visiting.remove(coordinate)
        cache[coordinate] = types
        return types
    }
}
