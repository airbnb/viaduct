package viaduct.engine.runtime2.model.registry

import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.Fragment
import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.MaterializeSelection
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ObjectSelection
import viaduct.engine.runtime2.model.ObjectSelectionForest
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.Selection
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.adopt
import viaduct.engine.runtime2.model.containsVariables
import viaduct.engine.runtime2.model.instantiateVariables
import viaduct.engine.runtime2.model.isParentField
import viaduct.engine.runtime2.model.mapSelections
import viaduct.engine.runtime2.model.materializeSelectionForestOf
import viaduct.engine.runtime2.model.select
import viaduct.engine.runtime2.model.usedVariables
import viaduct.graphql.schema.ViaductSchema

// Canonical registries require concrete field keys even when source selections use interfaces.
internal fun Fragment.normalizeRoot(
    expectedType: ViaductSchema.Object,
    role: String,
): MaterializeSelectionForest {
    require(nominalType == expectedType) {
        "$role type ${nominalType.name} does not match ${expectedType.name}"
    }
    return materializeSelections.flatMap { selection ->
        if (expectedType !in selection.possibleTypes) {
            materializeSelectionForestOf()
        } else {
            materializeSelectionForestOf(
                MaterializeSelection.of(
                    responseKey = selection.responseKey,
                    key = selection.key.objectKey(expectedType),
                    possibleTypes = setOf(expectedType),
                    inclusionCondition = selection.inclusionCondition,
                    fieldDirectives = selection.fieldDirectives,
                    subselections = selection.subselections,
                ),
            )
        }
    }
}

internal fun ObjectSelectionForest.partitionVariableDemand(selectionForestFactory: SelectionForestFactory): Pair<ObjectSelectionForest, ObjectSelectionForest> {
    val (static, dynamic) = partitionVariableSelections(selectionForestFactory)
    // Partitioning preserves concrete keys and root uniqueness in each part.
    return selectionForestFactory.objectSelectionForestOf(type, static.map { it as ObjectSelection }) to
        selectionForestFactory.objectSelectionForestOf(type, dynamic.map { it as ObjectSelection })
}

internal fun SelectionForest.partitionVariableDemand(selectionForestFactory: SelectionForestFactory?): Pair<SelectionForest, SelectionForest> {
    val (static, dynamic) = partitionVariableSelections(selectionForestFactory)
    return selectionForestFactory.adopt(static) to selectionForestFactory.adopt(dynamic)
}

private fun SelectionForest.partitionVariableSelections(selectionForestFactory: SelectionForestFactory?): Pair<List<Selection>, List<Selection>> {
    val static = mutableListOf<Selection>()
    val dynamic = mutableListOf<Selection>()
    forEach { selection ->
        if (selection.key.arguments.usedVariables().isNotEmpty() || selection.inclusionCondition !== InclusionCondition.Always) {
            dynamic += selection
        } else {
            val (staticChildren, dynamicChildren) = selection.subselections.partitionVariableDemand(selectionForestFactory)
            if (dynamicChildren.isEmpty()) {
                static += selection
            } else {
                static += selectionForestFactory.select(selection.key, selection.possibleTypes, staticChildren)
                dynamic += selectionForestFactory.select(selection.key, selection.possibleTypes, dynamicChildren)
            }
        }
    }
    return static to dynamic
}

internal fun MaterializeSelectionForest.usedVariables(): Set<Arguments.Variable> =
    buildSet {
        this@usedVariables.forEach { selection ->
            addAll(selection.key.arguments.usedVariables())
            addAll(selection.inclusionCondition.usedVariables())
            addAll(selection.subselections.usedVariables())
        }
    }

internal fun MaterializeSelectionForest.requireNoErroneousArguments() {
    forEach { selection ->
        require(selection.key.arguments != Arguments.Error) {
            "Registry fragment contains erroneous arguments for " +
                "${selection.key.field.containingDef.name}/${selection.key.field.name}"
        }
        selection.subselections.requireNoErroneousArguments()
    }
}

/** Instantiates one object- or Query-rooted fragment for resolution processing. */
internal fun instantiateResolverFragment(
    resolverOccurrenceId: ResolverOccurrenceId,
    constructionSelections: SelectionForest,
    usedVariableTemplates: Set<Arguments.Variable>,
    variables: Map<Arguments.Variable, VariableDefinition>,
    fieldPathInclusionConditions: Map<Arguments.Variable, List<InclusionCondition>>,
    sourceSelectionsTemplate: MaterializeSelectionForest? = null,
): ResolverFragment {
    val instantiatedSelections =
        if (usedVariableTemplates.isEmpty()) constructionSelections else constructionSelections.instantiateVariables(resolverOccurrenceId)
    // Normalization can remove conditions still needed by materialization aliases.
    val variableDefinitions =
        variables.mapNotNull { (variable, definition) ->
            if (variable !in usedVariableTemplates) return@mapNotNull null
            VariableInstanceDefinition.of(
                variable = variable.instantiate(resolverOccurrenceId),
                definition = definition,
            )
        }
    val pathVariableDefinitions =
        fieldPathInclusionConditions.map { (variable, conditions) ->
            val definition = variables.getValue(variable) as VariableDefinition.FromField
            val sourceSelections = sourceSelectionsTemplate?.let(definition::pathSelections)
            InstantiatedFieldPathDefinition.of(
                variable = variable.instantiate(resolverOccurrenceId),
                providerFragment = definition.providerFragment,
                path =
                    definition.path.mapIndexed { index, key ->
                        InstantiatedFieldPathElement.of(
                            key =
                                ObjectEngineResult.Key.of(
                                    field = key.field,
                                    arguments =
                                        key.arguments.instantiateVariables(
                                            key.field,
                                            resolverOccurrenceId,
                                        ),
                                ),
                            inclusionCondition =
                                conditions[index].mapVariables { template ->
                                    template.instantiate(resolverOccurrenceId)
                                },
                            sourceSelections =
                                sourceSelections?.get(index)?.instantiateVariables(resolverOccurrenceId)
                                    ?: materializeSelectionForestOf(),
                        )
                    },
            )
        }
    return ResolverFragment(
        resolverOccurrenceId = resolverOccurrenceId,
        constructionSelections = instantiatedSelections,
        variableDefinitions = variableDefinitions,
        pathVariableDefinitions = pathVariableDefinitions,
    )
}

internal fun Map<Arguments.Variable, VariableDefinition>.fieldPathInclusionConditions(
    providerFragment: ProviderFragment,
    materializeSelections: MaterializeSelectionForest,
): Map<Arguments.Variable, List<InclusionCondition>> =
    mapNotNull { (variable, definition) ->
        (definition as? VariableDefinition.FromField)
            ?.takeIf { it.providerFragment == providerFragment }
            ?.let { variable to it.inclusionConditions(materializeSelections) }
    }.toMap()

internal fun MaterializeSelectionForest.requireNoVariablesBeneathParent(inputOwner: String) {
    forEach { selection ->
        if (selection.inclusionCondition === InclusionCondition.Never) return@forEach
        require(
            selection.possibleTypes.all { possibleType ->
                val objectKey = selection.key.objectKey(possibleType)
                objectKey !is ObjectEngineResult.ParentKey ||
                    (objectKey.field.type.baseTypeDef as? ViaductSchema.CompositeTypeDef)
                        ?.possibleObjectTypes
                        .orEmpty()
                        .all { parentType ->
                            selection.subselections.usedVariablesApplicableTo(parentType).isEmpty()
                        }
            },
        ) {
            "$inputOwner must not use variables beneath @parent field " +
                "${selection.key.field.containingDef.name}/${selection.key.field.name}"
        }
        selection.subselections.requireNoVariablesBeneathParent(inputOwner)
    }
}

internal fun MaterializeSelectionForest.requireNoParentFieldSelections(inputOwner: String) {
    forEach { selection ->
        require(!selection.key.field.isParentField()) {
            "$inputOwner must not select @parent field ${selection.key.field.containingDef.name}/${selection.key.field.name}"
        }
        selection.subselections.requireNoParentFieldSelections(inputOwner)
    }
}

private fun MaterializeSelectionForest.usedVariablesApplicableTo(type: ViaductSchema.Object): Set<Arguments.Variable> {
    val variables = linkedSetOf<Arguments.Variable>()
    forEach { selection ->
        if (selection.inclusionCondition === InclusionCondition.Never) return@forEach
        if (type !in selection.possibleTypes) return@forEach
        val objectKey = selection.key.objectKey(type)
        variables += objectKey.arguments.usedVariables()
        variables += selection.inclusionCondition.usedVariables()
        val outputType = objectKey.field.type.baseTypeDef as? ViaductSchema.CompositeTypeDef
        outputType?.possibleObjectTypes?.forEach { possibleOutputType ->
            variables += selection.subselections.usedVariablesApplicableTo(possibleOutputType)
        }
    }
    return variables
}

internal fun SelectionForest.instantiateVariables(resolverOccurrenceId: ResolverOccurrenceId): SelectionForest {
    if (!containsVariables()) return this
    return mapSelections { selection ->
        Selection.of(
            key =
                if (selection.key.arguments is Arguments.Ground) {
                    selection.key
                } else {
                    ObjectEngineResult.Key.of(
                        field = selection.key.field,
                        arguments =
                            selection.key.arguments.instantiateVariables(
                                selection.key.field,
                                resolverOccurrenceId,
                            ),
                    )
                },
            possibleTypes = selection.possibleTypes,
            inclusionCondition =
                selection.inclusionCondition.mapVariables { variable ->
                    variable.instantiate(resolverOccurrenceId)
                },
            subselections =
                selection.subselections.instantiateVariables(
                    resolverOccurrenceId,
                ),
        )
    }
}

internal fun MaterializeSelectionForest.instantiateVariables(resolverOccurrenceId: ResolverOccurrenceId): MaterializeSelectionForest {
    if (!containsVariables()) return this
    return flatMap { selection ->
        materializeSelectionForestOf(
            MaterializeSelection.of(
                responseKey = selection.responseKey,
                key =
                    if (selection.key.arguments is Arguments.Ground) {
                        selection.key
                    } else {
                        ObjectEngineResult.Key.of(
                            field = selection.key.field,
                            arguments =
                                selection.key.arguments.instantiateVariables(
                                    selection.key.field,
                                    resolverOccurrenceId,
                                ),
                        )
                    },
                possibleTypes = selection.possibleTypes,
                inclusionCondition =
                    selection.inclusionCondition.mapVariables { variable ->
                        variable.instantiate(resolverOccurrenceId)
                    },
                fieldDirectives = selection.fieldDirectives,
                subselections =
                    selection.subselections.instantiateVariables(
                        resolverOccurrenceId,
                    ),
            ),
        )
    }
}
