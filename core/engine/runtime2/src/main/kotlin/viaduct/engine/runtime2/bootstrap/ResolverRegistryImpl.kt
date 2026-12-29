package viaduct.engine.runtime2.bootstrap

import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.Fragment
import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.NODE_REFERENCE_ID_PREFIX
import viaduct.engine.runtime2.model.NodeReferenceIdentity
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ObjectSelectionForest
import viaduct.engine.runtime2.model.ResolverOutputData
import viaduct.engine.runtime2.model.ResolverTarget
import viaduct.engine.runtime2.model.RootFieldReferenceData
import viaduct.engine.runtime2.model.Selection
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.decodeNodeReferenceId
import viaduct.engine.runtime2.model.emptyFragmentOf
import viaduct.engine.runtime2.model.engineObjectDataOf
import viaduct.engine.runtime2.model.fieldExpressions
import viaduct.engine.runtime2.model.flatMerge
import viaduct.engine.runtime2.model.forEachPossibleObjectField
import viaduct.engine.runtime2.model.inputType
import viaduct.engine.runtime2.model.matchingVariableTypes
import viaduct.engine.runtime2.model.merge
import viaduct.engine.runtime2.model.mutationNamespaceTypes
import viaduct.engine.runtime2.model.outputType
import viaduct.engine.runtime2.model.registry.Assumptions
import viaduct.engine.runtime2.model.registry.CheckerParentConstructionDemand
import viaduct.engine.runtime2.model.registry.CheckerResolverBase
import viaduct.engine.runtime2.model.registry.ConstructionDemandTemplate
import viaduct.engine.runtime2.model.registry.EmptyResolverInputCache
import viaduct.engine.runtime2.model.registry.EmptyResolverInputCacheOwner
import viaduct.engine.runtime2.model.registry.FieldCheckerResolver
import viaduct.engine.runtime2.model.registry.FieldResolverDefinition
import viaduct.engine.runtime2.model.registry.FieldResolverDependencies
import viaduct.engine.runtime2.model.registry.FieldValueResolver
import viaduct.engine.runtime2.model.registry.FragmentConstructionDemandTemplate
import viaduct.engine.runtime2.model.registry.FromArgument
import viaduct.engine.runtime2.model.registry.FromField
import viaduct.engine.runtime2.model.registry.MissingResolverException
import viaduct.engine.runtime2.model.registry.NodeResolverFunction
import viaduct.engine.runtime2.model.registry.ParentSelectionDemand
import viaduct.engine.runtime2.model.registry.ProviderFragment
import viaduct.engine.runtime2.model.registry.ResolutionExecutionContext
import viaduct.engine.runtime2.model.registry.ResolverRegistry
import viaduct.engine.runtime2.model.registry.TypeCheckerResolver
import viaduct.engine.runtime2.model.registry.VariableDeclaration
import viaduct.engine.runtime2.model.registry.VariableDefinition
import viaduct.engine.runtime2.model.registry.isCompatibleWithInclusionCondition
import viaduct.engine.runtime2.model.registry.mapVariables
import viaduct.engine.runtime2.model.registry.partitionVariableDemand
import viaduct.engine.runtime2.model.registry.requireNoErroneousArguments
import viaduct.engine.runtime2.model.render
import viaduct.engine.runtime2.model.requireArg
import viaduct.engine.runtime2.model.requireField
import viaduct.engine.runtime2.model.requireObjectField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.model.rootFieldReferenceDataOrNull
import viaduct.engine.runtime2.model.schemaType
import viaduct.engine.runtime2.model.selectionForestOf
import viaduct.engine.runtime2.model.usedVariables
import viaduct.engine.runtime2.resolution.FixedSuccessorDemandCache
import viaduct.engine.runtime2.resolution.FixedSuccessorDemandCacheOwner
import viaduct.engine.runtime2.resolution.framework.withAuthoritativeNodeId
import viaduct.engine.runtime2.schema.SourceSchemaAdapter
import viaduct.engine.runtime2.schema.ViaductAndGJSchema
import viaduct.engine.runtime2.schema.lowering.ALL_SOURCE_OBJECTS_TYPE
import viaduct.engine.runtime2.schema.lowering.LOWERED_TYPENAME_FIELD
import viaduct.engine.runtime2.schema.objectTypes
import viaduct.engine.runtime2.schema.sourceCompositeType
import viaduct.graphql.schema.ViaductSchema
import viaduct.graphql.schema.isNode
import viaduct.graphql.utils.GraphQLTypeRelation

/**
 * Assembles registrations whose definitions and targets belong to [schema]'s canonical lowered schema.
 *
 * Every prepared selection comes from [selectionForestFactory], which the registry exposes to its world.
 * An engine passes the factory it already used for its inputs. A directly assembled registry starts a new
 * world with its own factory.
 */
fun resolverRegistryOf(
    schema: ViaductAndGJSchema,
    nodeResolvers: Map<ViaductSchema.Object, NodeResolverFunction>,
    fieldResolvers: Map<ViaductSchema.Field, FieldResolverDefinition>,
    fieldCheckers: Map<ViaductSchema.ObjectField, FieldCheckerResolver> = emptyMap(),
    typeCheckers: Map<ViaductSchema.Object, TypeCheckerResolver> = emptyMap(),
    variableProviders: Map<Arguments.Variable, VariableDeclaration>,
    selectionForestFactory: SelectionForestFactory = SelectionForestFactory(),
): ResolverRegistry =
    resolverRegistryOf(
        schema,
        nodeResolvers,
        fieldResolvers,
        fieldCheckers,
        typeCheckers,
        variableProviders,
        selectionForestFactory,
        fieldDependenciesEnabled = emptyMap(),
    )

internal fun resolverRegistryOf(
    schema: ViaductAndGJSchema,
    nodeResolvers: Map<ViaductSchema.Object, NodeResolverFunction>,
    fieldResolvers: Map<ViaductSchema.Field, FieldResolverDefinition>,
    fieldCheckers: Map<ViaductSchema.ObjectField, FieldCheckerResolver>,
    typeCheckers: Map<ViaductSchema.Object, TypeCheckerResolver>,
    variableProviders: Map<Arguments.Variable, VariableDeclaration>,
    selectionForestFactory: SelectionForestFactory,
    fieldDependenciesEnabled: Map<ViaductSchema.ObjectField, (EngineExecutionContext?) -> Boolean>,
    argumentSelectionsPreserved: Map<ViaductSchema.ObjectField, (EngineExecutionContext?) -> Boolean> = emptyMap(),
): ResolverRegistry {
    fieldDependenciesEnabled.keys.forEach { field ->
        require(field in fieldResolvers) {
            "Dependency activation requires a registered resolver for ${field.containingDef.name}/${field.name}"
        }
    }
    argumentSelectionsPreserved.keys.forEach { field ->
        require(field in fieldResolvers) {
            "Argument selection preservation requires a registered resolver for ${field.containingDef.name}/${field.name}"
        }
    }
    val lowering = NodeResolverLowering(schema, nodeResolvers, fieldResolvers)
    val variablesProviderTemplates =
        lowering.fieldResolvers.flatMap { (field, resolver) ->
            resolver.variablesProviderNames.map { name ->
                Arguments.Variable.of(field as ViaductSchema.ObjectField, name)
            }
        }
    val allVariableTemplates = variableProviders.keys + variablesProviderTemplates
    require(allVariableTemplates.size == variableProviders.size + variablesProviderTemplates.size) {
        "A variable cannot have both a recipe and a variables provider"
    }
    val variablesByField =
        allVariableTemplates
            .groupBy(Arguments.Variable::fieldValueResolverField)
            .mapValues { (_, variables) ->
                variables.associateBy(Arguments.Variable::variableName)
            }
    val registryResolvers =
        lowering.fieldResolvers.mapValues { (field, resolver) ->
            val variablesByName = variablesByField[field].orEmpty()
            resolver
                .mapObjectFragment { fragment ->
                    fragment.mapVariables(selectionForestFactory) { variable ->
                        variablesByName[variable.variableName]
                            ?: variable
                    }
                }.mapQueryFragment { fragment ->
                    fragment.mapVariables(selectionForestFactory) { variable ->
                        variablesByName[variable.variableName]
                            ?: variable
                    }
                }
        }
    val registryVariableProviders =
        variableProviders.mapValues { (variable, declaration) ->
            val variablesByName = variablesByField.getValue(variable.fieldValueResolverField)
            when (declaration) {
                is FromField ->
                    declaration.mapVariables(selectionForestFactory) { referenced ->
                        variablesByName[referenced.variableName] ?: referenced
                    }
                else -> declaration
            }
        }
    return ResolverRegistryImpl(
        schema = schema.loweredSchema,
        fieldResolverDefinitions = registryResolvers,
        fieldCheckers = fieldCheckers.mapValues { (_, checker) -> checker.preparedWith(selectionForestFactory) },
        typeCheckers = typeCheckers.mapValues { (_, checker) -> checker.preparedWith(selectionForestFactory) },
        variableDeclarations = registryVariableProviders,
        selectionForestFactory = selectionForestFactory,
        fieldDependenciesEnabled = fieldDependenciesEnabled,
        argumentSelectionsPreserved = argumentSelectionsPreserved,
    )
}

/**
 * Composes node lookups into the canonical field-only world.
 *
 * Node-valued source fields retain their coordinates and return canonical root-field references
 * to the built-in `Query.node`. That built-in decodes the concrete type and
 * original ID, then dispatches to the corresponding raw node lookup.
 *
 * A lowered field must be declared as `Node` or a subtype whose every possible concrete type has a
 * raw node lookup. Mixed node-resolved and inline possible types are rejected at this composition
 * boundary.
 */
private class NodeResolverLowering(
    private val schemas: ViaductAndGJSchema,
    private val nodeResolvers: Map<ViaductSchema.Object, NodeResolverFunction>,
    rawFieldResolvers: Map<ViaductSchema.Field, FieldResolverDefinition>,
) {
    private val schema = schemas.loweredSchema
    private val sourceSchema = SourceSchemaAdapter(schema)
    private val nodeType: ViaductSchema.Interface? = canonicalNodeType()
    private val nodeFields: Set<ViaductSchema.ObjectField> = loweredNodeFields()

    val fieldResolvers: Map<ViaductSchema.Field, FieldResolverDefinition>

    init {
        validateRawFieldResolvers(rawFieldResolvers)

        val ordinaryResolvers = rawFieldResolvers.toMutableMap()
        nodeType?.let {
            val queryNode = schema.requireObjectField("Query", "node")
            ordinaryResolvers[queryNode] =
                nodeDispatchResolver(queryNode, ordinaryResolvers.getValue(queryNode))
        }
        val typenameResolvers =
            (schema.requireType(ALL_SOURCE_OBJECTS_TYPE) as ViaductSchema.Interface)
                .possibleObjectTypes
                .associate { type ->
                    val field = schema.requireObjectField(type.name, LOWERED_TYPENAME_FIELD)
                    field to
                        FieldResolverDefinition.of(
                            objectFragment = schema.emptyFragmentOf(type.name),
                            function = { _, _ -> type.name },
                        )
                }

        fieldResolvers = ordinaryResolvers + typenameResolvers
    }

    private fun canonicalNodeType(): ViaductSchema.Interface? {
        val candidate = schema.types["Node"]
        if (candidate == null && nodeResolvers.isEmpty()) return null
        return candidate as? ViaductSchema.Interface
            ?: throw IllegalArgumentException("Node resolvers require a canonical Node interface")
    }

    private fun loweredNodeFields(): Set<ViaductSchema.ObjectField> {
        nodeResolvers.forEach { (type, _) ->
            validateCanonicalType(type)
            require(
                schemas.typeRelations.relationUnwrapped(
                    schemas.sourceCompositeType(nodeType!!),
                    schemas.sourceCompositeType(type),
                ) == GraphQLTypeRelation.WiderThan,
            ) {
                "Node-resolver type ${type.name} does not implement Node"
            }
            validateNodeIdField(type)
        }

        return schemas.objectTypes
            .flatMap { it.fields }
            .mapNotNullTo(linkedSetOf()) { field ->
                if (!sourceSchema.typeExpr(field).baseTypeDef.isNode) return@mapNotNullTo null
                if (field.containingDef.name == "Query" && field.name == "node") {
                    return@mapNotNullTo null
                }
                val outputType =
                    sourceSchema.typeExpr(field).baseTypeDef as ViaductSchema.CompositeTypeDef
                val registeredTypes = outputType.possibleObjectTypes.filterTo(linkedSetOf()) {
                    it in nodeResolvers
                }
                val isDeclaredNode =
                    nodeType != null &&
                        schemas.typeRelations.relationUnwrapped(
                            schemas.sourceCompositeType(nodeType),
                            schemas.sourceCompositeType(outputType),
                        ) in
                        setOf(
                            GraphQLTypeRelation.Same,
                            GraphQLTypeRelation.WiderThan,
                        )
                require(isDeclaredNode) {
                    "Field ${field.containingDef.name}/${field.name} is not a Node-valued source field"
                }
                require(
                    registeredTypes.isEmpty() ||
                        registeredTypes == outputType.possibleObjectTypes,
                ) {
                    "Field ${field.containingDef.name}/${field.name} mixes node-resolved " +
                        "and inline object values; declare a Node output whose every possible type " +
                        "has a node resolver"
                }
                field
            }
    }

    private fun validateRawFieldResolvers(fieldResolvers: Map<ViaductSchema.Field, FieldResolverDefinition>) {
        val nodeIdFields = nodeResolvers.keys.mapTo(linkedSetOf(), ::validateNodeIdField)
        fieldResolvers.forEach { (field, resolver) ->
            validateCanonicalField(field, "field-resolver field")
            val typeName = field.containingDef.name
            require(field.containingDef is ViaductSchema.Object) {
                "Field resolver $typeName/${field.name} must belong to a concrete object type"
            }
            require(field !in nodeIdFields) {
                "Node id field $typeName/${field.name} cannot have a field resolver"
            }
            require(field.name != LOWERED_TYPENAME_FIELD) {
                "Generated field $typeName/$LOWERED_TYPENAME_FIELD cannot be supplied directly"
            }
            val fragmentType = resolver.objectFragment.nominalType
            require(schema.requireType(fragmentType.name) == fragmentType) {
                "${fragmentType.name} is not canonical in this registry's schema"
            }
            require(fragmentType == field.containingDef) {
                "Object fragment type ${fragmentType.name} does not match " +
                    "$typeName/${field.name}"
            }
        }
    }

    private fun nodeDispatchResolver(
        queryNode: ViaductSchema.ObjectField,
        rawQueryNode: FieldResolverDefinition,
    ): FieldResolverDefinition {
        require(rawQueryNode.objectFragment.materializeSelections.isEmpty()) {
            "Built-in Query/node cannot declare an object fragment"
        }
        return rawQueryNode.withNodeDispatch(
            isNodeDispatch = { arguments ->
                (arguments.fieldValues["id"] as? String)
                    ?.startsWith(NODE_REFERENCE_ID_PREFIX) == true
            },
            dispatch = { arguments, selections, executionContext ->
                val encodedId = arguments.fieldValues["id"] as? String
                    ?: throw IllegalArgumentException("Query.node id is not an ID")
                val identity =
                    decodeNodeReferenceId(queryNode, encodedId)
                        ?: throw IllegalArgumentException("Malformed encoded node reference")
                loadNode(identity, selections, executionContext)
            },
        )
    }

    private suspend fun loadNode(
        identity: NodeReferenceIdentity,
        selections: SelectionForest,
        executionContext: ResolutionExecutionContext,
    ): ResolverOutputData? {
        val (type, id) = identity
        val resolver = (nodeResolvers[type] ?: throw IllegalArgumentException("No node resolver for ${type.name}"))
            .forExecution(executionContext)
        val idField = validateNodeIdField(type)
        val nodeOwnedDemand =
            selections.filter { selection -> selection.key.field.name != idField.name }
        if (
            nodeOwnedDemand.isEmpty() &&
            resolver.mode == NodeResolverFunction.Mode.SELECTIVE
        ) {
            val includeId =
                selections.merge(type).byKey().keys.any { key -> key.field == idField }
            return engineObjectDataOf(
                type,
                if (includeId) mapOf(idField.name to id) else emptyMap(),
            )
        }
        val output = resolver(id, nodeOwnedDemand, executionContext)
        val sourceResult = output.rootFieldReferenceDataOrNull() ?: output
        if (sourceResult == null || sourceResult is EngineErrorData) return sourceResult
        if (sourceResult is RootFieldReferenceData) return sourceResult
        require(sourceResult is EngineObjectData.Sync) {
            "Node resolver for ${type.name} returned a non-object value"
        }
        val result = sourceResult
        val resultType = result.schemaType(schema)
        require(resultType == type) {
            "Node resolver for ${type.name} returned ${resultType.name}"
        }
        return result.withAuthoritativeNodeId(identity, selections)
    }

    private fun validateNodeIdField(type: ViaductSchema.Object): ViaductSchema.ObjectField {
        val idField =
            type.field("id")
                ?: throw IllegalArgumentException(
                    "Node-resolver type ${type.name} has no id field",
                )
        require(schema.requireField(type.name, "id") == idField) {
            "${type.name}/id is not canonical in this registry's schema"
        }
        require(idField.args.isEmpty()) {
            "Node id field ${type.name}/id must take no arguments"
        }
        require(
            (idField.type.baseTypeDef as? ViaductSchema.Scalar)?.name == "ID",
        ) {
            "Node id field ${type.name}/id must be ID-typed"
        }
        return idField
    }

    private fun validateCanonicalType(type: ViaductSchema.Object) {
        require(schema.requireType(type.name) == type) {
            "${type.name} is not canonical in this registry's schema"
        }
    }

    private fun validateCanonicalField(
        field: ViaductSchema.Field,
        role: String = "field",
    ) {
        val typeName = field.containingDef.name
        require(schema.requireField(typeName, field.name) == field) {
            "$typeName/${field.name} is not the canonical $role in this registry's schema"
        }
    }
}

private sealed interface DependencyVertex {
    data class Field(
        val field: ViaductSchema.ObjectField,
    ) : DependencyVertex

    data class Checker(
        val target: ResolverTarget,
    ) : DependencyVertex

    data class Variable(
        val variable: Arguments.Variable,
    ) : DependencyVertex
}

@Suppress("DEPRECATION")
private class ResolverRegistryImpl(
    private val schema: ViaductSchema,
    fieldResolverDefinitions: Map<ViaductSchema.Field, FieldResolverDefinition>,
    private val fieldCheckers: Map<ViaductSchema.ObjectField, FieldCheckerResolver>,
    private val typeCheckers: Map<ViaductSchema.Object, TypeCheckerResolver>,
    variableDeclarations: Map<Arguments.Variable, VariableDeclaration>,
    override val selectionForestFactory: SelectionForestFactory,
    fieldDependenciesEnabled: Map<ViaductSchema.ObjectField, (EngineExecutionContext?) -> Boolean>,
    private val argumentSelectionsPreserved: Map<ViaductSchema.ObjectField, (EngineExecutionContext?) -> Boolean>,
) : ResolverRegistry, FixedSuccessorDemandCacheOwner, EmptyResolverInputCacheOwner {
    override val emptyResolverInputCache = EmptyResolverInputCache()
    override val fixedSuccessorDemandCache = FixedSuccessorDemandCache()

    private val checkerParentDemand = (fieldCheckers.values + typeCheckers.values).associateWith { CheckerParentConstructionDemand() }

    private val typesWithoutTypeCheckers: Set<ViaductSchema.TypeDef> =
        schema.types.values.filterIsInstance<ViaductSchema.CompositeTypeDef>()
            .filterTo(HashSet()) { type -> type.possibleObjectTypes.none { it in typeCheckers } }

    private val sourceFieldResolvers = fieldResolverDefinitions
    private val fieldResolvers: Map<ViaductSchema.Field, FieldValueResolver>
    private val precomputedDemand: Map<ViaductSchema.ObjectField, Map<FieldResolverDependencies, ConstructionDemandTemplate>>
    private val parentSelectionDemand: Map<ViaductSchema.Object, Map<String, ParentSelectionDemand>>
    private val variablesProviderTemplates =
        fieldResolverDefinitions.flatMap { (field, resolver) ->
            resolver.variablesProviderNames.map { name ->
                Arguments.Variable.of(field as ViaductSchema.ObjectField, name)
            }
        }
    private val variableDefinitions =
        variableDeclarations.mapValues { (_, declaration) ->
            when (declaration) {
                is FromArgument ->
                    VariableDefinition.FromArgument.of(
                        argument = declaration.argument,
                        inputPath = declaration.inputPath,
                    )
                is FromField ->
                    VariableDefinition.FromField.of(
                        providerFragment = declaration.providerFragment,
                        path = declaration.keyPath,
                        responsePath = declaration.responsePath,
                    )
            }
        } + variablesProviderTemplates.associateWith { VariableDefinition.FromProvider }

    init {
        val mutationNamespaces = schema.mutationNamespaceTypes()
        val rootTypes = setOfNotNull(schema.queryTypeDef, schema.mutationTypeDef, schema.subscriptionTypeDef)
        fieldCheckers.forEach { (field, checker) ->
            require(checker.target.field == field) {
                "Field checker ${checker.target.field.containingDef.name}/${checker.target.field.name} does not belong to " +
                    "${field.containingDef.name}/${field.name}"
            }
        }
        fieldCheckers.filterKeys { it.containingDef in mutationNamespaces }.forEach { (field, checker) ->
            require(checker.objectFragment.isEmpty() && checker.queryFragment.isEmpty()) {
                "Mutation field checker ${field.containingDef.name}/${field.name} cannot declare object or Query fragments"
            }
        }
        typeCheckers.forEach { (type, checker) ->
            require(schema.requireType(type.name) == type) {
                "${type.name} is not the canonical type-checker type in this registry's schema"
            }
            require(type !in rootTypes) { "Root type ${type.name} cannot have a type checker" }
            if (type in mutationNamespaces) {
                require(checker.objectFragment.isEmpty() && checker.queryFragment.isEmpty()) {
                    "Mutation type checker ${type.name} cannot declare object or Query fragments"
                }
            }
            require(checker.target.type == type) {
                "Type checker ${checker.target.type.name} does not belong to ${type.name}"
            }
        }
        fieldResolverDefinitions.forEach { (field, resolver) ->
            resolver.objectFragment.materializeSelections.requireNoErroneousArguments()
            resolver.queryFragment?.materializeSelections?.requireNoErroneousArguments()
            if (field.containingDef in mutationNamespaces) {
                require(resolver.objectFragment.subselections.isEmpty() && resolver.queryFragment?.subselections?.isEmpty() != false) {
                    "Mutation resolver ${field.containingDef.name}/${field.name} cannot declare object or Query fragments; use ctx.query()"
                }
            }
            val typeName = field.containingDef.name
            require(field.containingDef is ViaductSchema.Object) {
                "Field resolver $typeName/${field.name} must belong to a concrete object type"
            }
            val fragmentType = resolver.objectFragment.nominalType
            require(schema.requireType(fragmentType.name) == fragmentType) {
                "${fragmentType.name} is not canonical in this registry's schema"
            }
            require(fragmentType == field.containingDef) {
                "Object fragment type ${fragmentType.name} does not match " +
                    "$typeName/${field.name}"
            }
            resolver.queryFragment?.let { queryFragment ->
                require(queryFragment.nominalType == schema.requireQueryTypeDef()) {
                    "Query fragment type ${queryFragment.nominalType.name} does not match Query"
                }
            }
        }
        val missingQueryFields =
            schema.requireQueryTypeDef().fields
                .filter { it !in fieldResolverDefinitions }
        require(missingQueryFields.isEmpty()) {
            "Query fields without field resolvers: " +
                missingQueryFields.map { it.name }.sorted().joinToString()
        }

        variableDeclarations.forEach { (variable, declaration) ->
            require(variable.fieldValueResolverField in fieldResolverDefinitions) {
                "Variable ${variable.variableName} belongs to an unregistered resolver"
            }
            when (declaration) {
                is FromArgument -> {
                    val resolver = fieldResolverDefinitions.getValue(variable.fieldValueResolverField)
                    require(declaration.argument.containingDef == variable.fieldValueResolverField) {
                        "Variable ${variable.variableName} argument " +
                            "${declaration.argument.name} does not belong to " +
                            "${variable.fieldValueResolverField.containingDef.name}/${variable.fieldValueResolverField.name}"
                    }
                    validateVariableUses(
                        variable = variable,
                        fragments = listOfNotNull(resolver.objectFragment, resolver.queryFragment),
                        sourceDescription =
                            "argument path " +
                                (
                                    listOf(declaration.argument.name) +
                                        declaration.inputPath.map(ViaductSchema.Field::name)
                                )
                                    .joinToString("."),
                        isCompatible = declaration::isCompatibleWith,
                        isCompatibleWithInclusionCondition =
                            declaration::isCompatibleWithInclusionCondition,
                    )
                }
                is FromField -> {
                    val resolver = fieldResolverDefinitions.getValue(variable.fieldValueResolverField)
                    val expectedType =
                        when (declaration.providerFragment) {
                            ProviderFragment.OBJECT -> variable.fieldValueResolverField.containingDef
                            ProviderFragment.QUERY -> schema.requireQueryTypeDef()
                        }
                    require(declaration.fragment.nominalType == expectedType) {
                        "Variable ${variable.variableName} declaration is not relative to " +
                            expectedType.name
                    }
                    val providerFragment =
                        when (declaration.providerFragment) {
                            ProviderFragment.OBJECT -> resolver.objectFragment
                            ProviderFragment.QUERY ->
                                requireNotNull(resolver.queryFragment) {
                                    "Variable ${variable.variableName} requires a Query fragment"
                                }
                        }
                    validateProviderContainment(
                        field = variable.fieldValueResolverField,
                        fragment = providerFragment,
                        providerFragment = declaration.providerFragment,
                    )
                    validateVariableUses(
                        variable = variable,
                        fragments = listOfNotNull(resolver.objectFragment, resolver.queryFragment),
                        sourceDescription =
                            "${declaration.providerFragment.name.lowercase()} provider path " +
                                declaration.responsePath.joinToString("."),
                        isCompatible = declaration::isCompatibleWith,
                        isCompatibleWithInclusionCondition =
                            declaration::isCompatibleWithInclusionCondition,
                    )
                }
            }
        }
        variablesProviderTemplates.forEach { variable ->
            val resolver = fieldResolverDefinitions.getValue(variable.fieldValueResolverField)
            val usedVariables =
                listOfNotNull(resolver.objectFragment, resolver.queryFragment)
                    .flatMap { fragment -> fragment.subselections.usedVariables() }
                    .toSet()
            require(variable in usedVariables) {
                "Variables provider declares unused variable ${variable.variableName} for " +
                    "${variable.fieldValueResolverField.containingDef.name}/${variable.fieldValueResolverField.name}"
            }
        }

        val objectFieldResolvers =
            fieldResolverDefinitions.mapKeys { (field, _) -> field as ViaductSchema.ObjectField }
        val outgoing =
            buildMap {
                objectFieldResolvers.forEach { (field, resolver) ->
                    put(
                        DependencyVertex.Field(field),
                        implicatedVertices(resolver.objectFragment, field) +
                            implicatedVertices(resolver.queryFragment, field),
                    )
                }
                (fieldCheckers.values + typeCheckers.values).forEach { checker ->
                    put(
                        DependencyVertex.Checker(checker.target),
                        implicatedVertices(checker.objectFragment, checked = false) +
                            implicatedVertices(checker.queryFragment, checked = false),
                    )
                }
                variableDefinitions.forEach { (variable, definition) ->
                    put(
                        DependencyVertex.Variable(variable),
                        when (definition) {
                            VariableDefinition.FromProvider -> emptySet<DependencyVertex>()
                            is VariableDefinition.FromArgument -> emptySet<DependencyVertex>()
                            is VariableDefinition.FromField -> {
                                val resolver = fieldResolverDefinitions.getValue(variable.fieldValueResolverField)
                                val providerFragment = when (definition.providerFragment) {
                                    ProviderFragment.OBJECT -> resolver.objectFragment
                                    ProviderFragment.QUERY -> requireNotNull(resolver.queryFragment)
                                }
                                val conditions = definition.inclusionConditions(providerFragment.materializeSelections)
                                val providerType =
                                    when (definition.providerFragment) {
                                        ProviderFragment.OBJECT -> variable.fieldValueResolverField.containingDef
                                        ProviderFragment.QUERY -> schema.requireQueryTypeDef()
                                    }
                                implicatedVertices(
                                    Fragment.of(
                                        providerType,
                                        definition.path.toSelectionForest(
                                            setOf(providerType),
                                            conditions,
                                        ),
                                    ),
                                    variable.fieldValueResolverField,
                                )
                            }
                        },
                    )
                }
            }
        val assembledResolvers = mutableMapOf<ViaductSchema.Field, FieldValueResolver>()
        dependencyOrder(outgoing).forEach { site ->
            when (site) {
                is DependencyVertex.Field -> {
                    val definition = fieldResolverDefinitions.getValue(site.field)
                    assembledResolvers[site.field] =
                        definition.assemble(
                            queryType = schema.requireQueryTypeDef(),
                            variables =
                                variableDefinitions.filterKeys { variable ->
                                    variable.fieldValueResolverField == site.field
                                },
                            validateObjectFragment = { fragment ->
                                validateProviderContainment(
                                    field = site.field,
                                    fragment = fragment,
                                    providerFragment = ProviderFragment.OBJECT,
                                )
                            },
                            field = site.field,
                            selectionForestFactory = selectionForestFactory,
                        ).withDependenciesEnabled(fieldDependenciesEnabled[site.field])
                }
                is DependencyVertex.Variable, is DependencyVertex.Checker -> Unit
            }
        }
        this.fieldResolvers = assembledResolvers
        val parentCompiler = ParentConstructionDemandCompiler(Assumptions.of(schema, this))
        parentCompiler.prepare(assembledResolvers.values, fieldCheckers.values + typeCheckers.values)
        precomputedDemand = precomputeConstructionDemand(parentCompiler)
        parentSelectionDemand = parentCompiler.finish()
        fixedSuccessorDemandCache.prepare(schema, this, argumentSelectionsPreserved.keys)
    }

    override fun contains(field: ViaductSchema.ObjectField): Boolean {
        return field in fieldResolvers
    }

    override fun preservesArgumentSelections(
        field: ViaductSchema.ObjectField,
        engineExecutionContext: EngineExecutionContext?,
    ): Boolean = argumentSelectionsPreserved[field]?.invoke(engineExecutionContext) ?: false

    override fun createRootQueryInput(): EngineObjectData.Sync {
        val query = schema.requireQueryTypeDef()
        return engineObjectDataOf(schemaType = query)
    }

    override fun resolver(field: ViaductSchema.ObjectField): FieldValueResolver {
        return fieldResolvers[field]
            ?: throw MissingResolverException(field.containingDef.name, field.name)
    }

    override fun fieldChecker(field: ViaductSchema.ObjectField): FieldCheckerResolver? {
        return fieldCheckers[field]
    }

    override fun precomputedConstructionDemand(
        field: ViaductSchema.ObjectField,
        context: EngineExecutionContext?,
    ): ConstructionDemandTemplate? = precomputedDemand[field]?.get(resolver(field).dependenciesFor(context))

    override fun checkerParentDemand(checker: CheckerResolverBase<*>): CheckerParentConstructionDemand =
        requireNotNull(checkerParentDemand[checker]) {
            "Parent demand is available only for a checker returned by this registry's fieldChecker or typeChecker: ${checker.target.render()}"
        }

    override fun parentSelectionDemand(type: ViaductSchema.Object): Map<String, ParentSelectionDemand> = parentSelectionDemand[type].orEmpty()

    private fun precomputeConstructionDemand(parentCompiler: ParentConstructionDemandCompiler): Map<ViaductSchema.ObjectField, Map<FieldResolverDependencies, ConstructionDemandTemplate>> {
        val queryType = schema.requireQueryTypeDef()
        return buildMap {
            fieldResolvers.forEach { (field, resolver) ->
                fun fragmentDemand(demand: ObjectSelectionForest): FragmentConstructionDemandTemplate {
                    val (reusable, templated) = demand.partitionVariableDemand(selectionForestFactory)
                    return FragmentConstructionDemandTemplate(
                        reusableDemand = reusable,
                        reusableParentDemand = parentCompiler.compile(reusable),
                        templatedDemand = templated,
                        templatedParentDemand = parentCompiler.compile(templated),
                    )
                }
                val objectField = field as ViaductSchema.ObjectField
                put(
                    objectField,
                    resolver.dependencyAlternatives.associateWith { inputs ->
                        val objectDemand = fragmentDemand(inputs.objectFragment)
                        val queryDemand = fragmentDemand(inputs.queryFragment)
                        ConstructionDemandTemplate(
                            objectDemand = objectDemand,
                            queryDemand = queryDemand,
                            queryRootDemand = when {
                                objectField.containingDef != queryType -> null
                                inputs.objectFragment.isEmpty() -> queryDemand
                                inputs.queryFragment.isEmpty() -> objectDemand
                                else -> fragmentDemand(listOf(inputs.objectFragment, inputs.queryFragment).flatMerge(queryType, selectionForestFactory))
                            },
                        )
                    }
                )
            }
        }
    }

    override fun typeChecker(type: ViaductSchema.Object): TypeCheckerResolver? {
        require(schema.requireType(type.name) == type) {
            "${type.name} is not canonical in this registry's schema"
        }
        return typeCheckers[type]
    }

    override fun isFieldCheckerFinal(field: ViaductSchema.ObjectField): Boolean {
        val type = field.outputType
        return type.isList || type.baseTypeDef is ViaductSchema.SimpleTypeDef || type.baseTypeDef in typesWithoutTypeCheckers
    }

    private fun validateProviderContainment(
        field: ViaductSchema.ObjectField,
        fragment: Fragment,
        providerFragment: ProviderFragment,
    ) {
        variableDefinitions.forEach { (variable, definition) ->
            if (variable.fieldValueResolverField != field) return@forEach
            if (
                definition !is VariableDefinition.FromField ||
                definition.providerFragment != providerFragment
            ) {
                return@forEach
            }
            require(fragment.subselections.containsProviderPath(definition.path)) {
                "Variable ${variable.variableName} provider path is not contained by " +
                    "${field.containingDef.name}/${field.name} " +
                    "${providerFragment.name.lowercase()} fragment"
            }
        }
    }

    private fun validateVariableUses(
        variable: Arguments.Variable,
        fragments: List<Fragment>,
        sourceDescription: String,
        isCompatible: (
            ViaductSchema.TypeExpr<ViaductSchema.InputTypeDef>,
            Boolean,
        ) -> Boolean,
        isCompatibleWithInclusionCondition: () -> Boolean,
    ) {
        fragments
            .flatMap { fragment -> fragment.subselections.variableUses(variable) }
            .forEach { use ->
                require(
                    when (use) {
                        is VariableUse.Argument ->
                            isCompatible(
                                use.typeExpr,
                                use.hasDefault,
                            )
                        VariableUse.InclusionCondition ->
                            isCompatibleWithInclusionCondition()
                    },
                ) {
                    "Variable ${variable.variableName} $sourceDescription is incompatible " +
                        when (use) {
                            is VariableUse.Argument -> "with one of its argument locations"
                            VariableUse.InclusionCondition ->
                                "with an inclusion-condition location"
                        }
                }
            }
    }

    private fun SelectionForest.containsProviderPath(providerPath: List<ObjectEngineResult.Key>): Boolean {
        val provider = providerPath.first()
        val remaining = providerPath.drop(1)
        return toSelectionList().any { selection ->
            selection.key == provider &&
                (
                    remaining.isEmpty() ||
                        selection.subselections.containsProviderPath(remaining)
                )
        }
    }

    private fun SelectionForest.toSelectionList(): List<Selection> =
        buildList {
            this@toSelectionList.forEach(::add)
        }

    private sealed interface VariableUse {
        data class Argument(
            val typeExpr: ViaductSchema.TypeExpr<ViaductSchema.InputTypeDef>,
            val hasDefault: Boolean,
        ) : VariableUse

        data object InclusionCondition : VariableUse
    }

    private fun SelectionForest.variableUses(variable: Arguments.Variable): List<VariableUse> =
        buildList {
            this@variableUses.forEach { selection ->
                if (selection.key.arguments != Arguments.Error) {
                    selection.key.arguments.fieldExpressions().forEach { (name, value) ->
                        val argument = selection.key.field.requireArg(name)
                        addAll(
                            value
                                .matchingVariableTypes(
                                    variable = variable,
                                    typeExpr = argument.inputType,
                                    hasDefault = argument.hasDefault,
                                ).map { (typeExpr, hasDefault) ->
                                    VariableUse.Argument(typeExpr, hasDefault)
                                },
                        )
                    }
                }
                if (variable in selection.inclusionCondition.usedVariables()) {
                    add(VariableUse.InclusionCondition)
                }
                addAll(selection.subselections.variableUses(variable))
            }
        }

    private fun List<ObjectEngineResult.Key>.toSelectionForest(
        possibleTypes: Set<ViaductSchema.Object>,
        conditions: List<InclusionCondition>,
    ): SelectionForest {
        val key = first()
        val remaining = drop(1)
        val outputType = key.field.type.baseTypeDef
        val selection = selectionForestFactory.selectionOf(
            key = key,
            possibleTypes = possibleTypes,
            inclusionCondition = conditions.first(),
            subselections =
                if (remaining.isEmpty()) {
                    selectionForestOf()
                } else {
                    require(outputType is ViaductSchema.CompositeTypeDef)
                    remaining.toSelectionForest(outputType.possibleObjectTypes, conditions.drop(1))
                },
        )
        return selectionForestFactory.selectionForestOf(listOf(selection))
    }

    private fun implicatedVertices(
        fragment: Fragment?,
        ownerField: ViaductSchema.ObjectField,
    ): Set<DependencyVertex> {
        if (fragment == null) return emptySet()
        val variables = fragment.subselections.usedVariables()
        variables.forEach { variable ->
            require(variable in variableDefinitions) {
                "Missing variable definition: \$${variable.variableName}"
            }
            require(variable.fieldValueResolverField == ownerField) {
                "Variable \$${variable.variableName} is not defined by " +
                    "${ownerField.containingDef.name}/${ownerField.name}"
            }
        }
        return implicatedVertices(fragment.subselections, checked = true) + variables.map(DependencyVertex::Variable)
    }

    private fun implicatedVertices(
        selections: SelectionForest,
        checked: Boolean,
    ): Set<DependencyVertex> =
        buildSet {
            // Conditions, argument values, and source-supplied values cannot excuse a potential cycle.
            selections.forEachPossibleObjectField { field ->
                if (field in sourceFieldResolvers) add(DependencyVertex.Field(field))
                if (checked) {
                    fieldCheckers[field]?.let { add(DependencyVertex.Checker(it.target)) }
                    (field.type.baseTypeDef as? ViaductSchema.CompositeTypeDef)?.possibleObjectTypes.orEmpty().forEach { outputType ->
                        typeCheckers[outputType]?.let { add(DependencyVertex.Checker(it.target)) }
                    }
                }
            }
        }

    private fun dependencyOrder(
        outgoing: Map<DependencyVertex, Set<DependencyVertex>>,
        remaining: Set<DependencyVertex> = outgoing.keys,
        ordered: List<DependencyVertex> = emptyList(),
    ): List<DependencyVertex> {
        if (remaining.isEmpty()) return ordered

        val ready =
            remaining.filterTo(linkedSetOf()) { site ->
                outgoing.getValue(site).none { dependency -> dependency in remaining }
            }
        require(ready.isNotEmpty()) {
            "Resolver fragments contain a demand cycle: " + remaining.joinToString { site ->
                when (site) {
                    is DependencyVertex.Field -> "value:${site.field.containingDef.name}/${site.field.name}"
                    is DependencyVertex.Checker -> site.target.render()
                    is DependencyVertex.Variable -> "variable:${site.variable.variableName}"
                }
            }
        }
        return dependencyOrder(
            outgoing = outgoing,
            remaining = remaining - ready,
            ordered = ordered + ready,
        )
    }
}

private val Arguments.Variable.fieldValueResolverField: ViaductSchema.ObjectField
    get() = (target as ResolverTarget.FieldValueResolverTarget).field
