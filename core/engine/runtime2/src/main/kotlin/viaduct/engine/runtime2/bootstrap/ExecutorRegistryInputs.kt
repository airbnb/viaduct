@file:Suppress("DEPRECATION")

package viaduct.engine.runtime2.bootstrap

import graphql.schema.GraphQLCompositeType
import graphql.schema.GraphQLObjectType
import graphql.schema.GraphQLOutputType
import graphql.schema.GraphQLTypeUtil
import viaduct.engine.api.Coordinate
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.EngineSchema
import viaduct.engine.api.EngineSelectionSet
import viaduct.engine.api.RequiredSelectionSet
import viaduct.engine.api.ResolvedEngineObjectData
import viaduct.engine.api.ResolverMetadata
import viaduct.engine.api.instrumentation.resolver.ResolverInstrumentationContext
import viaduct.engine.api.spi.CheckerExecutor
import viaduct.engine.api.spi.FieldResolverExecutor
import viaduct.engine.api.spi.FieldSelectivityProvider
import viaduct.engine.api.spi.NodeResolverExecutor
import viaduct.engine.runtime.CheckerDispatcher
import viaduct.engine.runtime.DispatcherExecutionContext
import viaduct.engine.runtime.DispatcherRegistry
import viaduct.engine.runtime.EngineObjectDataFactory
import viaduct.engine.runtime.FieldResolverDispatcher
import viaduct.engine.runtime.NodeResolverDispatcher
import viaduct.engine.runtime.QueryPlanExecutionCondition
import viaduct.engine.runtime.ResolverVariableDefinitions
import viaduct.engine.runtime.retainCheckerVariables
import viaduct.engine.runtime2.execution.NodeDemandSelections
import viaduct.engine.runtime2.execution.Runtime2EngineExecutionContext
import viaduct.engine.runtime2.execution.toEngineSelectionSet
import viaduct.engine.runtime2.execution.toNodeSelectionSet
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.FromEnvironment
import viaduct.engine.runtime2.model.InclusionCondition
import viaduct.engine.runtime2.model.MaterializeSelection
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ResolverOutputData
import viaduct.engine.runtime2.model.ResolverTarget
import viaduct.engine.runtime2.model.RootFieldReferenceData
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.SelectionForestFactory
import viaduct.engine.runtime2.model.emptyFragmentOf
import viaduct.engine.runtime2.model.engineObjectDataOf
import viaduct.engine.runtime2.model.guardedBy
import viaduct.engine.runtime2.model.inputType
import viaduct.engine.runtime2.model.isMutationNamespaceField
import viaduct.engine.runtime2.model.materializeSelectionForestOf
import viaduct.engine.runtime2.model.mutationNamespaceTypes
import viaduct.engine.runtime2.model.registry.CheckerInput
import viaduct.engine.runtime2.model.registry.FieldCheckerResolver
import viaduct.engine.runtime2.model.registry.FieldResolverDefinition
import viaduct.engine.runtime2.model.registry.NodeResolverFunction
import viaduct.engine.runtime2.model.registry.ProviderFragment
import viaduct.engine.runtime2.model.registry.ResolutionExecutionContext
import viaduct.engine.runtime2.model.registry.ResolverFragmentTemplates
import viaduct.engine.runtime2.model.registry.SelectiveFieldResolverFunction
import viaduct.engine.runtime2.model.registry.TypeCheckerResolver
import viaduct.engine.runtime2.model.registry.VariableDeclaration
import viaduct.engine.runtime2.model.registry.VariableDefinition
import viaduct.engine.runtime2.model.registry.fieldResolverOf
import viaduct.engine.runtime2.model.registry.nodeResolverOf
import viaduct.engine.runtime2.model.registry.normalizeRoot
import viaduct.engine.runtime2.model.registry.selectionAwareFieldResolverOf
import viaduct.engine.runtime2.model.registry.selectiveFieldResolverOf
import viaduct.engine.runtime2.model.registry.selectiveNodeResolverOf
import viaduct.engine.runtime2.model.registry.usedVariables
import viaduct.engine.runtime2.model.requireArg
import viaduct.engine.runtime2.model.requireField
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.requireType
import viaduct.engine.runtime2.model.rootFieldReferenceDataOrNull
import viaduct.engine.runtime2.model.schemaType
import viaduct.engine.runtime2.model.selectionForestOf
import viaduct.engine.runtime2.model.usedVariables
import viaduct.engine.runtime2.resolution.currentVariablesProviderResolutionContext
import viaduct.engine.runtime2.schema.ParsedSpecFragment
import viaduct.engine.runtime2.schema.SourceSchemaAdapter
import viaduct.engine.runtime2.schema.ViaductAndGJSchema
import viaduct.engine.runtime2.schema.canonicalizeProvidedVariables
import viaduct.engine.runtime2.schema.inferVariableTypes
import viaduct.engine.runtime2.schema.specFragmentFromDocument
import viaduct.errors.handleTenantErrors
import viaduct.errors.resultOfTenantCallSuspend
import viaduct.graphql.schema.ViaductSchema
import viaduct.graphql.utils.ParsedSelections

/** Airbnb-only conversion of resolver results to canonical runtime2 values. */
@Deprecated("Airbnb use only")
fun interface ResolverOutputAdapter {
    suspend fun adapt(
        value: Any?,
        type: GraphQLOutputType,
        demand: SelectionForest,
        context: EngineExecutionContext,
    ): ResolverOutputData?
}

class ExecutorRegistryInputs(
    val fieldResolvers: Map<ViaductSchema.Field, FieldResolverDefinition>,
    val nodeResolvers: Map<ViaductSchema.Object, NodeResolverFunction>,
    val variableProviders: Map<Arguments.Variable, VariableDeclaration>,
    val fieldCheckers: Map<ViaductSchema.ObjectField, FieldCheckerResolver> = emptyMap(),
    val typeCheckers: Map<ViaductSchema.Object, TypeCheckerResolver> = emptyMap(),
)

/** Returned resolver functions retain [context]; do not share them across independent request contexts. */
fun executorRegistryInputs(
    fullSchema: EngineSchema,
    schemas: ViaductAndGJSchema,
    fieldExecutors: Iterable<Pair<Coordinate, FieldResolverExecutor>>,
    nodeExecutors: Iterable<Pair<String, NodeResolverExecutor>>,
    context: EngineExecutionContext,
    selectionForestFactory: SelectionForestFactory,
    fieldSelectivityProvider: FieldSelectivityProvider = FieldSelectivityProvider.Never,
    includeDefaultQueryNodeResolvers: Boolean = true,
): ExecutorRegistryInputs =
    executorRegistryInputs(
        fullSchema = fullSchema,
        schemas = schemas,
        fieldExecutors = fieldExecutors,
        nodeExecutors = nodeExecutors,
        compilationContext = context,
        contextForInvocation = { context },
        selectionForestFactory = selectionForestFactory,
        fieldSelectivityProvider = fieldSelectivityProvider,
        includeDefaultQueryNodeResolvers = includeDefaultQueryNodeResolvers,
    )

private fun executorRegistryInputs(
    fullSchema: EngineSchema,
    schemas: ViaductAndGJSchema,
    fieldExecutors: Iterable<Pair<Coordinate, FieldResolverExecutor>>,
    nodeExecutors: Iterable<Pair<String, NodeResolverExecutor>>,
    compilationContext: EngineExecutionContext?,
    contextForInvocation: (ResolutionExecutionContext) -> EngineExecutionContext,
    selectionForestFactory: SelectionForestFactory,
    fieldSelectivityProvider: FieldSelectivityProvider,
    includeDefaultQueryNodeResolvers: Boolean,
    outputAdapter: ResolverOutputAdapter? = null,
    selectionSetConverter: ((SelectionForest, ViaductSchema.CompositeTypeDef, EngineExecutionContext) -> EngineSelectionSet)? = null,
    nodeSelectionSetConverter: ((SelectionForest, ViaductSchema.CompositeTypeDef, EngineExecutionContext) -> NodeDemandSelections)? = null,
    batchingNodeTypes: Set<String> = emptySet(),
): ExecutorRegistryInputs {
    val fieldResolverExecutors = fieldExecutors.toList()
    val nodeResolverExecutors = nodeExecutors.toList()
    validateExecutorRegistrations(fieldResolverExecutors, nodeResolverExecutors)
    val schema = schemas.loweredSchema
    val sourceSchema = SourceSchemaAdapter(schema)
    val mutationOnlyNamespaces = mutationOnlyNamespaceFields(schemas, sourceSchema)
    val runtime2ContextForInvocation: (ResolutionExecutionContext) -> EngineExecutionContext =
        { resolutionContext ->
            Runtime2EngineExecutionContext(
                contextForInvocation(resolutionContext),
                schemas,
                resolutionContext,
                selectionForestFactory,
            )
        }
    val variableProviders = linkedMapOf<Arguments.Variable, VariableDeclaration>()
    val suppliedEntries =
        fieldResolverExecutors.mapNotNull { (coordinate, executor) ->
            val field =
                sourceSchema.field(coordinate.first, coordinate.second)
                    as? ViaductSchema.ObjectField
                    ?: throw IllegalArgumentException(
                        "Field executor ${coordinate.render()} does not map to a concrete object field",
                    )
            if (field in mutationOnlyNamespaces) return@mapNotNull null
            val sourceField =
                requireNotNull(fullSchema.schema.getObjectType(coordinate.first))
                    .getFieldDefinition(coordinate.second)
            val objectSelections = executor.objectSelectionSet?.parseFragment(schemas, field, selectionForestFactory)
            val querySelections = executor.querySelectionSet?.parseFragment(schemas, field, selectionForestFactory)
            val objectFragment = objectSelections?.fragment ?: schema.emptyFragmentOf(field.containingDef.name)
            val queryFragment = querySelections?.fragment ?: schema.emptyFragmentOf(schema.requireQueryTypeDef().name)
            val variables =
                executor.compileVariableDeclarations(
                    schema = schemas,
                    field = field,
                    objectFragment = objectSelections,
                    queryFragment = querySelections,
                    context = compilationContext,
                    contextForInvocation =
                        runtime2ContextForInvocation.takeIf { compilationContext == null },
                )
            variables.declarations
                .forEach { (variable, declaration) ->
                    require(variableProviders.put(variable, declaration) == null) {
                        "Duplicate variable provider \$${variable.variableName} for ${coordinate.render()}"
                    }
                }

            suspend fun invokeExecutor(
                input: EngineObjectData.Sync,
                queryValue: EngineObjectData.Sync,
                arguments: Arguments.Resolved,
                selections: EngineSelectionSet?,
                executorContext: EngineExecutionContext,
                adapterContext: EngineExecutionContext,
                demand: SelectionForest,
            ): ResolverOutputData? {
                val selector =
                    FieldResolverExecutor.Selector(
                        arguments = arguments.fieldValues,
                        selections = selections,
                        syncObjectValueGetter = { input },
                        syncQueryValueGetter = { queryValue },
                    )
                val output =
                    executor.batchResolve(listOf(selector), executorContext)[selector]
                        ?: Result.failure(
                            IllegalStateException(
                                "Field executor ${coordinate.render()} omitted its selector",
                            ),
                        )
                return output.fold(
                    onSuccess = {
                        if (outputAdapter != null) {
                            outputAdapter.adapt(it, sourceField.type, demand, adapterContext)
                        } else {
                            it
                        }
                    },
                    onFailure = EngineErrorData::of,
                )
            }
            val isSelective =
                executor.isSelective || fieldSelectivityProvider.isSelective(coordinate)
            val resolverFunction: SelectiveFieldResolverFunction =
                { input, queryValue, arguments, selections, _, resolutionContext ->
                    val executorContext = runtime2ContextForInvocation(resolutionContext)
                    val selectionSet =
                        (field.type.baseTypeDef as? ViaductSchema.CompositeTypeDef)?.let {
                                type ->
                            type.takeIf { fullSchema.schema.getType(it.name) != null }
                                ?.let { selectionSetConverter?.invoke(selections, it, contextForInvocation(resolutionContext)) ?: selections.toEngineSelectionSet(it, fullSchema) }
                        }
                    invokeExecutor(
                        input,
                        queryValue,
                        arguments,
                        selectionSet,
                        executorContext,
                        contextForInvocation(resolutionContext),
                        selections,
                    )
                }
            val resolver =
                if (isSelective) {
                    selectiveFieldResolverOf(objectFragment, queryFragment, resolverFunction)
                } else {
                    selectionAwareFieldResolverOf(objectFragment, queryFragment, resolverFunction)
                }
            val resolverWithVariablesProvider =
                variables.provider?.let { provider ->
                    resolver.withVariablesProvider(variables.providerNames, provider)
                } ?: resolver
            field to
                when (executor.metadata) {
                    ResolverMetadata.QUERY_NODE, ResolverMetadata.QUERY_NODES -> resolverWithVariablesProvider.returningTypesNamedByIds()
                    else -> resolverWithVariablesProvider
                }
        }

    val supplied = suppliedEntries.toMap()
    require(supplied.size == suppliedEntries.size) {
        "Field executor coordinates must map to distinct canonical fields"
    }
    return ExecutorRegistryInputs(
        fieldResolvers =
            supplied +
                namespaceFieldResolvers(fullSchema, schema, sourceSchema, supplied.keys + mutationOnlyNamespaces) +
                if (includeDefaultQueryNodeResolvers) {
                    builtInNodeFieldResolvers(
                        fullSchema,
                        schema,
                        requireNotNull(compilationContext),
                        supplied.keys,
                    )
                } else {
                    emptyMap()
                },
        variableProviders = variableProviders,
        nodeResolvers =
            nodeResolversFromExecutors(
                fullSchema,
                schemas,
                nodeResolverExecutors,
                contextForInvocation,
                selectionForestFactory,
                outputAdapter,
                selectionSetConverter,
                nodeSelectionSetConverter,
                batchingNodeTypes,
            ),
    )
}

/**
 * Adapts production dispatchers into runtime2 resolver functions.
 *
 * The adapter discovers registrations through schema-coordinate lookups and keeps dispatcher
 * invocation as the physical resolver boundary. Checker required-selection sets are lowered
 * to runtime2's paired object/Query inputs while checker execution remains dispatcher-backed.
 */
fun dispatcherRegistryInputs(
    fullSchema: EngineSchema,
    schemas: ViaductAndGJSchema,
    dispatcherRegistry: DispatcherRegistry,
    selectionForestFactory: SelectionForestFactory,
    fieldSelectivityProvider: FieldSelectivityProvider = FieldSelectivityProvider.Never,
): ExecutorRegistryInputs =
    dispatcherRegistryInputs(
        fullSchema = fullSchema,
        schemas = schemas,
        dispatcherRegistry = dispatcherRegistry,
        selectionForestFactory = selectionForestFactory,
        fieldSelectivityProvider = fieldSelectivityProvider,
        outputAdapter = null,
        selectionSetConverter = null,
    )

/**
 * Airbnb-only dispatcher adaptation hooks.
 * @param outputAdapter Airbnb use only: converts field and node results to runtime2 values.
 * @param selectionSetConverter Airbnb use only: converts runtime2 demand to executor selections.
 * @param nodeSelectionSetConverter Airbnb use only: converts node demand for lookups that share a loader; required with [selectionSetConverter].
 * @param canEvaluateCheckerConditionEarly Called at startup to identify field-checker RSS conditions that
 * depend only on request context and stay stable for the operation. Runtime2 evaluates them during fetch planning.
 */
@Deprecated("Airbnb use only")
fun dispatcherRegistryInputs(
    fullSchema: EngineSchema,
    schemas: ViaductAndGJSchema,
    dispatcherRegistry: DispatcherRegistry,
    selectionForestFactory: SelectionForestFactory,
    fieldSelectivityProvider: FieldSelectivityProvider = FieldSelectivityProvider.Never,
    outputAdapter: ResolverOutputAdapter? = null,
    selectionSetConverter: ((SelectionForest, ViaductSchema.CompositeTypeDef, EngineExecutionContext) -> EngineSelectionSet)? = null,
    nodeSelectionSetConverter: ((SelectionForest, ViaductSchema.CompositeTypeDef, EngineExecutionContext) -> NodeDemandSelections)? = null,
    canEvaluateCheckerConditionEarly: ((RequiredSelectionSet) -> Boolean)? = null,
): ExecutorRegistryInputs {
    val objectTypes =
        fullSchema.schema.allTypesAsList
            .filterIsInstance<GraphQLObjectType>()
            .filterNot { it.name.startsWith("__") }
    val sourceSchema = SourceSchemaAdapter(schemas.loweredSchema)
    val fieldExecutors =
        objectTypes.flatMap { type ->
            type.fieldDefinitions.mapNotNull { field ->
                dispatcherRegistry
                    .getFieldResolverDispatcher(type.name, field.name)
                    ?.let { dispatcher ->
                        val coordinate = type.name to field.name
                        coordinate to DispatcherFieldExecutor(coordinate, dispatcher)
                    }
            }
        }
    val nodeDispatchers =
        objectTypes.mapNotNull { type ->
            dispatcherRegistry.getNodeResolverDispatcher(type.name)?.let { type.name to it }
        }
    val nodeExecutors = nodeDispatchers.map { (name, dispatcher) -> name to DispatcherNodeExecutor(name, dispatcher) }
    val batchingNodeTypes = nodeDispatchers.filter { (_, dispatcher) -> dispatcher.isBatching }.mapTo(mutableSetOf()) { it.first }
    val contextForInvocation: (ResolutionExecutionContext) -> EngineExecutionContext =
        { resolutionContext ->
            resolutionContext.engineExecutionContext as? DispatcherExecutionContext
                ?: error("Runtime2 dispatcher invocation requires a DispatcherExecutionContext")
        }
    val adapted = executorRegistryInputs(
        fullSchema = fullSchema,
        schemas = schemas,
        fieldExecutors = fieldExecutors,
        nodeExecutors = nodeExecutors,
        compilationContext = null,
        contextForInvocation = contextForInvocation,
        selectionForestFactory = selectionForestFactory,
        fieldSelectivityProvider = fieldSelectivityProvider,
        includeDefaultQueryNodeResolvers = false,
        outputAdapter = outputAdapter,
        selectionSetConverter = selectionSetConverter,
        nodeSelectionSetConverter = nodeSelectionSetConverter,
        batchingNodeTypes = batchingNodeTypes,
    )
    val queryType = schemas.loweredSchema.requireQueryTypeDef()
    val earlyCheckerCondition = canEvaluateCheckerConditionEarly?.let(::earlyCheckerConditions)
    val fieldCheckers =
        objectTypes.flatMap { sourceType ->
            sourceType.fieldDefinitions.mapNotNull { sourceField ->
                dispatcherRegistry
                    .getFieldCheckerDispatcher(sourceType.name, sourceField.name)
                    ?.let { dispatcher ->
                        val field = sourceSchema.field(sourceType.name, sourceField.name)
                        require(field is ViaductSchema.ObjectField) {
                            "Field checker ${sourceType.name}.${sourceField.name} does not map to " +
                                "a concrete object field"
                        }
                        field to
                            fieldCheckerResolver(
                                schemas = schemas,
                                field = field,
                                queryType = queryType,
                                dispatcher = dispatcher,
                                contextForInvocation = contextForInvocation,
                                selectionForestFactory = selectionForestFactory,
                                earlyCheckerCondition = earlyCheckerCondition,
                            )
                    }
            }
        }.toMap()
    val typeCheckers =
        objectTypes.mapNotNull { sourceType ->
            dispatcherRegistry.getTypeCheckerDispatcher(sourceType.name)?.let { dispatcher ->
                val type = schemas.loweredSchema.requireType(sourceType.name)
                require(type is ViaductSchema.Object) {
                    "Type checker ${sourceType.name} does not map to a concrete object type"
                }
                type to
                    typeCheckerResolver(
                        schemas = schemas,
                        type = type,
                        queryType = queryType,
                        dispatcher = dispatcher,
                        contextForInvocation = contextForInvocation,
                        selectionForestFactory = selectionForestFactory,
                    )
            }
        }.toMap()
    return ExecutorRegistryInputs(
        fieldResolvers = adapted.fieldResolvers,
        nodeResolvers = adapted.nodeResolvers,
        variableProviders = adapted.variableProviders,
        fieldCheckers = fieldCheckers,
        typeCheckers = typeCheckers,
    )
}

private fun earlyCheckerConditions(canEvaluate: (RequiredSelectionSet) -> Boolean): (RequiredSelectionSet) -> FromEnvironment? =
    { required ->
        if (canEvaluate(required)) {
            val condition = required.executionCondition
            FromEnvironment {
                handleTenantErrors("QueryPlanExecutionCondition.shouldExecute") { condition.shouldExecute(null) }
            }
        } else {
            null
        }
    }

private fun fieldCheckerResolver(
    schemas: ViaductAndGJSchema,
    field: ViaductSchema.ObjectField,
    queryType: ViaductSchema.Object,
    dispatcher: CheckerDispatcher,
    contextForInvocation: (ResolutionExecutionContext) -> EngineExecutionContext,
    selectionForestFactory: SelectionForestFactory,
    earlyCheckerCondition: ((RequiredSelectionSet) -> FromEnvironment?)?,
): FieldCheckerResolver {
    val inputs =
        checkerInputs(
            schemas,
            ResolverTarget.FieldCheckerTarget(field),
            dispatcher,
            contextForInvocation,
            selectionForestFactory,
            earlyCheckerCondition,
        )
    return FieldCheckerResolver.of(
        field = field,
        queryType = queryType,
        fragmentTemplates = inputs.fragmentTemplates,
        selectionForestFactory = selectionForestFactory,
    ) { arguments, values, resolutionContext ->
        dispatcher.execute(
            arguments = arguments.fieldValues,
            objectDataFactories = inputs.factories(values),
            context = checkerInvocationContext(schemas, resolutionContext, contextForInvocation, selectionForestFactory),
            checkerType = CheckerExecutor.CheckerType.FIELD,
        )
    }
}

private fun typeCheckerResolver(
    schemas: ViaductAndGJSchema,
    type: ViaductSchema.Object,
    queryType: ViaductSchema.Object,
    dispatcher: CheckerDispatcher,
    contextForInvocation: (ResolutionExecutionContext) -> EngineExecutionContext,
    selectionForestFactory: SelectionForestFactory,
): TypeCheckerResolver {
    val inputs =
        checkerInputs(
            schemas,
            ResolverTarget.TypeCheckerTarget(type),
            dispatcher,
            contextForInvocation,
            selectionForestFactory,
        )
    return TypeCheckerResolver.of(
        type = type,
        queryType = queryType,
        fragmentTemplates = inputs.fragmentTemplates,
        selectionForestFactory = selectionForestFactory,
    ) { values, resolutionContext ->
        dispatcher.execute(
            arguments = emptyMap(),
            objectDataFactories = inputs.factories(values),
            context = checkerInvocationContext(schemas, resolutionContext, contextForInvocation, selectionForestFactory),
            checkerType = CheckerExecutor.CheckerType.TYPE,
        )
    }
}

private fun checkerInvocationContext(
    schemas: ViaductAndGJSchema,
    resolutionContext: ResolutionExecutionContext,
    contextForInvocation: (ResolutionExecutionContext) -> EngineExecutionContext,
    selectionForestFactory: SelectionForestFactory,
): EngineExecutionContext =
    Runtime2EngineExecutionContext(
        contextForInvocation(resolutionContext),
        schemas,
        resolutionContext,
        selectionForestFactory,
    )

private enum class CheckerInputRoot {
    OBJECT,
    QUERY,
}

private class CheckerInputs(
    val fragmentTemplates: Map<String, ResolverFragmentTemplates>,
    private val outerRoots: Map<String, CheckerInputRoot>,
) {
    fun factories(values: Map<String, CheckerInput>): Map<String, EngineObjectDataFactory> =
        outerRoots.mapValues { (name, root) ->
            EngineObjectDataFactory {
                val value = values.getValue(name)
                when (root) {
                    CheckerInputRoot.OBJECT -> value.objectValue
                    CheckerInputRoot.QUERY -> value.queryValue
                }
            }
        }
}

private fun checkerInputs(
    schemas: ViaductAndGJSchema,
    target: ResolverTarget,
    dispatcher: CheckerDispatcher,
    contextForInvocation: (ResolutionExecutionContext) -> EngineExecutionContext,
    selectionForestFactory: SelectionForestFactory,
    earlyCheckerCondition: ((RequiredSelectionSet) -> FromEnvironment?)? = null,
): CheckerInputs {
    val variableDefinitions = dispatcher.variableDefinitions
    val compiled =
        dispatcher.requiredSelectionSets.mapValues { (name, required) ->
            compileCheckerInput(
                schemas = schemas,
                target = target,
                name = name,
                required = required,
                variableDefinitions = variableDefinitions.getValue(name),
                contextForInvocation = contextForInvocation,
                selectionForestFactory = selectionForestFactory,
                earlyCheckerCondition = earlyCheckerCondition,
            )
        }
    return CheckerInputs(
        fragmentTemplates = compiled.mapValues { (_, input) -> input.templates },
        outerRoots = compiled.mapValues { (_, input) -> input.outerRoot },
    )
}

private class CompiledCheckerInput(
    val templates: ResolverFragmentTemplates,
    val outerRoot: CheckerInputRoot,
)

private fun compileCheckerInput(
    schemas: ViaductAndGJSchema,
    target: ResolverTarget,
    name: String,
    required: RequiredSelectionSet?,
    variableDefinitions: ResolverVariableDefinitions,
    contextForInvocation: (ResolutionExecutionContext) -> EngineExecutionContext,
    selectionForestFactory: SelectionForestFactory,
    earlyCheckerCondition: ((RequiredSelectionSet) -> FromEnvironment?)?,
): CompiledCheckerInput {
    if (required == null) {
        return CompiledCheckerInput(
            ResolverFragmentTemplates(
                objectFragmentTemplate = materializeSelectionForestOf(),
                queryFragmentTemplate = materializeSelectionForestOf(),
            ),
            CheckerInputRoot.OBJECT,
        )
    }

    val compiler =
        CheckerInputCompiler(
            schemas = schemas,
            target = target,
            inputName = name,
            variableDefinitions = variableDefinitions,
            contextForInvocation = contextForInvocation,
            selectionForestFactory = selectionForestFactory,
            earlyCheckerCondition = earlyCheckerCondition,
        )
    val outerRoot = compiler.add(required)
    return CompiledCheckerInput(compiler.templates(), outerRoot)
}

/**
 * Compiles dispatcher-supplied checker variable declarations into one runtime2 fragment pair.
 *
 * Opaque RSS execution conditions become private provider-backed Boolean guards. This preserves
 * runtime2's frozen resolver API while preventing excluded RSS fields from activating.
 * Runtime2 can evaluate eligible request-only conditions during fetch planning.
 */
private class CheckerInputCompiler(
    private val schemas: ViaductAndGJSchema,
    private val target: ResolverTarget,
    private val inputName: String,
    private val variableDefinitions: ResolverVariableDefinitions,
    private val contextForInvocation: (ResolutionExecutionContext) -> EngineExecutionContext,
    private val selectionForestFactory: SelectionForestFactory,
    private val earlyCheckerCondition: ((RequiredSelectionSet) -> FromEnvironment?)?,
) {
    private var objectSelections: MaterializeSelectionForest = materializeSelectionForestOf()
    private var querySelections: MaterializeSelectionForest = materializeSelectionForestOf()
    private val variables = linkedMapOf<Arguments.Variable, VariableDefinition>()
    private val conditionProviders = linkedMapOf<String, Pair<InclusionCondition, QueryPlanExecutionCondition>>()
    private val variableConditions = linkedMapOf<String, InclusionCondition>()
    private val staticallyExcludedNames = linkedSetOf<String>()
    private val reservedVariableNames =
        mutableSetOf<String>().apply {
            addAll(variableDefinitions.fromArguments.variableNames)
            addAll(variableDefinitions.fromObjectFields.variableNames)
            addAll(variableDefinitions.fromQueryFields.variableNames)
            addAll(variableDefinitions.fromFunction?.variableNames.orEmpty())
        }
    private var nextConditionVariable = 0
    private val parsedSelections = mutableListOf<ParsedSelections>()

    fun add(required: RequiredSelectionSet): CheckerInputRoot {
        val outerRoot = rootOf(required)
        addSelections(required)
        addVariableDefinitions()
        return outerRoot
    }

    private fun addSelections(
        required: RequiredSelectionSet,
        enclosingCondition: InclusionCondition = InclusionCondition.Always,
    ) {
        parsedSelections += required.selections
        val fragment =
            schemas.specFragmentFromDocument(
                document = required.selections.toDocument(),
                selectionForestFactory = selectionForestFactory,
                variableTarget = target,
            ).fragment
        val root = rootOf(required)
        val rootType = when (root) {
            CheckerInputRoot.OBJECT -> target.checkerObjectType()
            CheckerInputRoot.QUERY -> schemas.loweredSchema.requireQueryTypeDef()
        }
        // Statically excluded selections stay in the template so materialization reads them as null.
        val selections = fragment.normalizeRoot(rootType, "Checker fragment")
        if (selections.isEmpty()) return
        val earlyCondition = earlyCheckerCondition?.invoke(required)
        val condition = enclosingCondition.and(earlyCondition ?: conditionFor(required.executionCondition, enclosingCondition))
        val referencedNames = selections.withoutStaticallyExcludedSelections().usedVariables().mapTo(linkedSetOf()) { it.variableName }
        referencedNames.forEach { name ->
            variableConditions[name] = variableConditions[name]?.or(condition) ?: condition
        }
        when (root) {
            CheckerInputRoot.OBJECT -> objectSelections += selections.guardedBy(condition)
            CheckerInputRoot.QUERY -> querySelections += selections.guardedBy(condition)
        }
        // Variable declarations come from the dispatcher. The legacy graph is traversed only to
        // retain the nested selection templates on which from-field declarations depend.
        required.variablesResolvers
            .filter { resolver -> resolver.variableNames.any(referencedNames::contains) }
            .mapNotNull { it.requiredSelectionSet }
            .forEach { addSelections(it, condition) }
    }

    private fun addVariableDefinitions() {
        // Root normalization can remove the only reference to a dispatcher's variable.
        val usedNames =
            (objectSelections.withoutStaticallyExcludedSelections().usedVariables() + querySelections.withoutStaticallyExcludedSelections().usedVariables())
                .mapTo(linkedSetOf()) { it.variableName }
        variableDefinitions.fromArguments.variables.filterKeys { it in usedNames }.forEach { (name, path) ->
            addFromArgument(name, path)
        }
        variableDefinitions.fromObjectFields.variables.filterKeys { it in usedNames }.forEach { (name, path) ->
            addFromField(name, path, CheckerInputRoot.OBJECT)
        }
        variableDefinitions.fromQueryFields.variables.filterKeys { it in usedNames }.forEach { (name, path) ->
            addFromField(name, path, CheckerInputRoot.QUERY)
        }
        (variableDefinitions.fromFunction?.variableNames.orEmpty() + conditionProviders.keys).filter { it in usedNames }.forEach { name ->
            putVariable(name, VariableDefinition.FromProvider)
        }
        // A variable used only by statically excluded selections is bound to null without running its definition.
        (objectSelections.usedVariables() + querySelections.usedVariables())
            .map { it.variableName }
            .filterNot(usedNames::contains)
            .forEach { name ->
                staticallyExcludedNames += name
                putVariable(name, VariableDefinition.FromProvider)
            }
    }

    fun templates(): ResolverFragmentTemplates {
        val retainedNames = variables.keys.mapTo(linkedSetOf()) { it.variableName } - staticallyExcludedNames
        val conditions = conditionProviders.filterKeys { it in retainedNames }
        val provider = variableDefinitions.fromFunction?.retainCheckerVariables(retainedNames)
        val providedNames = provider?.variableNames.orEmpty().intersect(retainedNames)
        val providerTypes = if (providedNames.isEmpty()) emptyMap() else schemas.inferVariableTypes(parsedSelections)
        return ResolverFragmentTemplates(
            objectFragmentTemplate = objectSelections,
            queryFragmentTemplate = querySelections,
            variables = variables,
            variablesProvider =
                if (providedNames.isEmpty() && conditions.isEmpty() && staticallyExcludedNames.isEmpty()) {
                    null
                } else {
                    { arguments ->
                        val conditionValues = buildMap<String, Boolean> {
                            conditions.forEach { (name, guardedCondition) ->
                                val (enclosingCondition, condition) = guardedCondition
                                // A null DFE is valid when execution has no field environment.
                                put(name, enclosingCondition.includeWith { getValue(it.variableName) } && condition.shouldExecute(null))
                            }
                        }
                        val activeNames = providedNames.filterTo(linkedSetOf()) { name ->
                            variableConditions.getValue(name).includeWith { conditionValues.getValue(it.variableName) }
                        }
                        val activeProvider = provider?.retainCheckerVariables(activeNames)
                        val values = activeProvider?.let {
                            val resolved =
                                it.provideVariables(
                                    engineObjectDataOf(target.checkerObjectType()),
                                    arguments.fieldValues,
                                    checkerInvocationContext(
                                        schemas,
                                        currentVariablesProviderResolutionContext(),
                                        contextForInvocation,
                                        selectionForestFactory,
                                    ),
                                )
                            check(resolved.keys == it.variableNames) {
                                "Checker variables provider $inputName returned invalid variables: " +
                                    "expected ${it.variableNames}, got ${resolved.keys}"
                            }
                            schemas.canonicalizeProvidedVariables(resolved, providerTypes)
                        }.orEmpty()
                        buildMap {
                            putAll(conditionValues)
                            // Inactive variable bindings retain the provider's key contract; their guarded selections cannot read them.
                            providedNames.forEach { name -> put(name, values[name]) }
                            staticallyExcludedNames.forEach { name -> put(name, null) }
                        }
                    }
                },
        )
    }

    private fun conditionFor(
        condition: QueryPlanExecutionCondition,
        enclosingCondition: InclusionCondition,
    ): InclusionCondition {
        if (condition === QueryPlanExecutionCondition.ALWAYS_EXECUTE) return InclusionCondition.Always
        val name =
            generateSequence { "__engine2ExecutionCondition${nextConditionVariable++}" }
                .first { it !in reservedVariableNames }
        reservedVariableNames += name
        conditionProviders[name] = enclosingCondition to condition
        val variable = Arguments.Variable.of(target, name)
        return InclusionCondition.requires(mapOf(variable to true))
    }

    private fun rootOf(required: RequiredSelectionSet): CheckerInputRoot {
        val objectTypeName = target.checkerObjectTypeName()
        return when (required.selections.typeName) {
            objectTypeName -> CheckerInputRoot.OBJECT
            schemas.graphQLSchema.queryType.name -> CheckerInputRoot.QUERY
            else ->
                throw IllegalArgumentException(
                    "Checker input $inputName is rooted at ${required.selections.typeName}; " +
                        "expected $objectTypeName or Query",
                )
        }
    }

    private fun addFromArgument(
        name: String,
        path: String,
    ) {
        val field =
            (target as? ResolverTarget.FieldCheckerTarget)?.field
                ?: throw IllegalArgumentException(
                    "Type checker input $inputName cannot define variable $name " +
                        "from an argument",
                )
        val components = path.split('.')
        val argumentName = components.firstOrNull()
            ?: throw IllegalArgumentException("Argument path for variable $name is empty")
        val argument = field.requireArg(argumentName)
        var inputType = argument.inputType.baseTypeDef
        val inputPath =
            components.drop(1).map { component ->
                val input = inputType as? ViaductSchema.Input
                    ?: throw IllegalArgumentException(
                        "Argument path for variable $name cannot traverse $inputType",
                    )
                val pathField = input.requireField(component)
                inputType = pathField.inputType.baseTypeDef
                pathField
            }
        putVariable(
            name,
            VariableDefinition.FromArgument.of(argument, inputPath),
        )
    }

    private fun addFromField(
        name: String,
        path: String,
        root: CheckerInputRoot,
    ) {
        val responsePath = path.split('.')
        val providerSelections =
            when (root) {
                CheckerInputRoot.OBJECT -> objectSelections
                CheckerInputRoot.QUERY -> querySelections
            }
        putVariable(
            name,
            VariableDefinition.FromField.of(
                providerFragment =
                    when (root) {
                        CheckerInputRoot.OBJECT -> ProviderFragment.OBJECT
                        CheckerInputRoot.QUERY -> ProviderFragment.QUERY
                    },
                path = providerSelections.keysAtResponsePath(responsePath, name),
                responsePath = responsePath,
            ),
        )
    }

    private fun putVariable(
        name: String,
        definition: VariableDefinition,
    ) {
        val variable = Arguments.Variable.of(target, name)
        val existing = variables[variable]
        require(existing == null || existing == definition) {
            "Checker input $inputName defines variable $name inconsistently"
        }
        variables[variable] = definition
    }
}

private fun MaterializeSelectionForest.withoutStaticallyExcludedSelections(): MaterializeSelectionForest =
    flatMap { selection ->
        if (selection.inclusionCondition === InclusionCondition.Never) {
            materializeSelectionForestOf()
        } else {
            materializeSelectionForestOf(
                MaterializeSelection.of(
                    responseKey = selection.responseKey,
                    key = selection.key,
                    possibleTypes = selection.possibleTypes,
                    inclusionCondition = selection.inclusionCondition,
                    fieldDirectives = selection.fieldDirectives,
                    subselections = selection.subselections.withoutStaticallyExcludedSelections(),
                ),
            )
        }
    }

private fun ResolverTarget.checkerObjectTypeName(): String =
    when (this) {
        is ResolverTarget.FieldCheckerTarget -> field.containingDef.name
        is ResolverTarget.TypeCheckerTarget -> type.name
        is ResolverTarget.FieldValueResolverTarget -> error("A value resolver cannot own checker inputs")
    }

private fun ResolverTarget.checkerObjectType(): ViaductSchema.Object =
    when (this) {
        is ResolverTarget.FieldCheckerTarget -> field.containingDef
        is ResolverTarget.TypeCheckerTarget -> type
        is ResolverTarget.FieldValueResolverTarget -> error("A value resolver cannot own checker inputs")
    }

private fun MaterializeSelectionForest.keysAtResponsePath(
    responsePath: List<String>,
    variableName: String,
): List<ObjectEngineResult.Key> {
    require(responsePath.isNotEmpty()) { "Field path for variable $variableName is empty" }
    var current = this
    return responsePath.map { responseKey ->
        val matches = mutableListOf<viaduct.engine.runtime2.model.MaterializeSelection>()
        current.forEach { selection ->
            if (selection.responseKey == responseKey) matches += selection
        }
        require(matches.isNotEmpty()) {
            "Field path for variable $variableName has no selection named $responseKey"
        }
        val key = matches.first().key
        require(matches.all { it.key == key }) {
            "Field path for variable $variableName has incompatible selections named $responseKey"
        }
        current = matches.fold(materializeSelectionForestOf()) { selections, match ->
            selections + match.subselections
        }
        key
    }
}

/** Field-executor-shaped shim whose invocation remains dispatcher-backed. */
private class DispatcherFieldExecutor(
    private val coordinate: Coordinate,
    private val dispatcher: FieldResolverDispatcher,
) : FieldResolverExecutor {
    override val objectSelectionSet get() = dispatcher.objectSelectionSet
    override val querySelectionSet get() = dispatcher.querySelectionSet
    override val argumentVariables get() = dispatcher.variableDefinitions.fromArguments
    override val objectFieldVariables get() = dispatcher.variableDefinitions.fromObjectFields
    override val queryFieldVariables get() = dispatcher.variableDefinitions.fromQueryFields
    override val variablesFromFunctionProvider get() = dispatcher.variableDefinitions.fromFunction
    override val isSelective get() = dispatcher.isSelective
    override val resolverId: String get() = coordinate.render()
    override val metadata get() = dispatcher.resolverMetadata
    override val isBatching: Boolean = false

    override suspend fun batchResolve(
        selectors: List<FieldResolverExecutor.Selector>,
        context: EngineExecutionContext,
        instrumentationContext: ResolverInstrumentationContext?,
    ): Map<FieldResolverExecutor.Selector, Result<Any?>> {
        require(selectors.size == 1) {
            "Runtime2 dispatcher shims require singleton field invocations"
        }
        val selector = selectors.single()
        return mapOf(
            selector to
                resultOfTenantCallSuspend {
                    dispatcher.resolve(
                        arguments = selector.arguments,
                        objectValueFactory = EngineObjectDataFactory { selector.syncObjectValueGetter() },
                        queryValueFactory = EngineObjectDataFactory { selector.syncQueryValueGetter() },
                        selections = selector.selections,
                        context = context,
                        instrumentationContext = instrumentationContext,
                    )
                },
        )
    }
}

/** Node-executor-shaped shim whose invocation remains dispatcher-backed. */
private class DispatcherNodeExecutor(
    override val typeName: String,
    private val dispatcher: NodeResolverDispatcher,
) : NodeResolverExecutor {
    override val metadata get() = dispatcher.resolverMetadata
    override val isBatching: Boolean = false
    override val isSelective get() = dispatcher.isSelective

    override suspend fun resolve(
        selectors: List<NodeResolverExecutor.Selector>,
        context: EngineExecutionContext,
        instrumentationContext: ResolverInstrumentationContext?,
    ): Map<NodeResolverExecutor.Selector, Result<EngineObjectData>> {
        require(selectors.size == 1) {
            "Runtime2 dispatcher shims require singleton node invocations"
        }
        val selector = selectors.single()
        return mapOf(
            selector to
                resultOfTenantCallSuspend {
                    dispatcher.resolve(selector.id, selector.selections, context, instrumentationContext)
                },
        )
    }
}

private fun mutationOnlyNamespaceFields(
    schemas: ViaductAndGJSchema,
    sourceSchema: SourceSchemaAdapter,
): Set<ViaductSchema.ObjectField> {
    val mutationTypes = schemas.loweredSchema.mutationNamespaceTypes()
    if (mutationTypes.isEmpty()) return emptySet()
    val ordinaryTypes = mutableSetOf<String>()

    fun visit(type: GraphQLOutputType) {
        val composite = GraphQLTypeUtil.unwrapAll(type) as? GraphQLCompositeType ?: return
        schemas.typeRelations.possibleObjectTypes(composite).forEach { obj ->
            if (ordinaryTypes.add(obj.name)) {
                obj.fieldDefinitions.forEach { visit(it.type) }
            }
        }
    }

    visit(schemas.graphQLSchema.queryType)
    schemas.graphQLSchema.subscriptionType?.let(::visit)
    mutationTypes.forEach { type ->
        val sourceType = requireNotNull(schemas.graphQLSchema.getObjectType(type.name)) {
            "Mutation namespace type ${type.name} is missing from the source schema"
        }
        sourceType.fieldDefinitions.forEach { sourceField ->
            val field = sourceSchema.field(type.name, sourceField.name) as ViaductSchema.ObjectField
            if (!field.isMutationNamespaceField()) visit(sourceField.type)
        }
    }
    return mutationTypes.filterNot { it.name in ordinaryTypes }
        .flatMap { it.fields.filter { field -> field.isMutationNamespaceField() } }
        .toSet()
}

private fun namespaceFieldResolvers(
    fullSchema: EngineSchema,
    schema: ViaductSchema,
    sourceSchema: SourceSchemaAdapter,
    excludedFields: Set<ViaductSchema.Field>,
): Map<ViaductSchema.Field, FieldResolverDefinition> =
    fullSchema.schema.allTypesAsList
        .filterIsInstance<GraphQLObjectType>()
        .flatMap { sourceParent ->
            sourceParent.fieldDefinitions.mapNotNull { sourceField ->
                val sourceOutput = GraphQLTypeUtil.unwrapAll(sourceField.type) as? GraphQLObjectType
                    ?: return@mapNotNull null
                if (!sourceOutput.hasAppliedDirective("namespaceType")) return@mapNotNull null
                val field = sourceSchema.field(sourceParent.name, sourceField.name)
                require(field is ViaductSchema.ObjectField) {
                    "Namespace field ${sourceParent.name}/${sourceField.name} " +
                        "does not map to a concrete object field"
                }
                if (field in excludedFields) return@mapNotNull null
                val outputType = schema.requireType(sourceOutput.name)
                require(outputType is ViaductSchema.Object) {
                    "Namespace field ${sourceParent.name}/${sourceField.name} " +
                        "does not return a canonical object"
                }
                field to
                    fieldResolverOf(schema.emptyFragmentOf(field.containingDef.name)) { _, _ ->
                        engineObjectDataOf(outputType)
                    }
            }
        }.toMap()

private fun RequiredSelectionSet.parseFragment(
    schema: ViaductAndGJSchema,
    field: ViaductSchema.ObjectField,
    selectionForestFactory: SelectionForestFactory,
): ParsedSpecFragment =
    schema.specFragmentFromDocument(
        document = selections.toDocument(),
        selectionForestFactory = selectionForestFactory,
        variableField = field,
    )

private fun builtInNodeFieldResolvers(
    fullSchema: EngineSchema,
    schema: ViaductSchema,
    context: EngineExecutionContext,
    suppliedFields: Set<ViaductSchema.Field>,
): Map<ViaductSchema.Field, FieldResolverDefinition> {
    val sourceSchema = SourceSchemaAdapter(schema)
    val query = schema.emptyFragmentOf(schema.requireQueryTypeDef().name)
    return buildMap {
        fullSchema.schema.queryType.getFieldDefinition("node")?.let { sourceField ->
            val field = sourceSchema.field(fullSchema.schema.queryType.name, sourceField.name)
            if (field !in suppliedFields) {
                put(
                    field,
                    fieldResolverOf(query) { _, arguments ->
                        nodeReference(arguments.fieldValues["id"], context)
                    }.returningTypesNamedByIds(),
                )
            }
        }
        fullSchema.schema.queryType.getFieldDefinition("nodes")?.let { sourceField ->
            val field = sourceSchema.field(fullSchema.schema.queryType.name, sourceField.name)
            if (field !in suppliedFields) {
                put(
                    field,
                    fieldResolverOf(query) { _, arguments ->
                        val ids = arguments.fieldValues["ids"]
                        if (ids !is List<*>) {
                            EngineErrorData.of()
                        } else {
                            ids.map { nodeReference(it, context) }
                        }
                    }.returningTypesNamedByIds(),
                )
            }
        }
    }
}

private fun nodeReference(
    globalId: Any?,
    context: EngineExecutionContext,
): Any {
    if (globalId !is String) return EngineErrorData.of()
    return try {
        val (typeName) = context.globalIDCodec.deserialize(globalId)
        val type =
            context.fullSchema.schema.getObjectType(typeName)
                ?: return EngineErrorData.of()
        if (type.interfaces.none { it.name == "Node" }) return EngineErrorData.of()
        requireNotNull(context.createNodeReference(globalId, type).rootFieldReferenceDataOrNull())
    } catch (_: IllegalArgumentException) {
        EngineErrorData.of()
    }
}

private fun nodeResolversFromExecutors(
    fullSchema: EngineSchema,
    schemas: ViaductAndGJSchema,
    nodeResolverExecutors: List<Pair<String, NodeResolverExecutor>>,
    contextForInvocation: (ResolutionExecutionContext) -> EngineExecutionContext,
    selectionForestFactory: SelectionForestFactory,
    outputAdapter: ResolverOutputAdapter?,
    selectionSetConverter: ((SelectionForest, ViaductSchema.CompositeTypeDef, EngineExecutionContext) -> EngineSelectionSet)?,
    nodeSelectionSetConverter: ((SelectionForest, ViaductSchema.CompositeTypeDef, EngineExecutionContext) -> NodeDemandSelections)?,
    batchingNodeTypes: Set<String>,
): Map<ViaductSchema.Object, NodeResolverFunction> {
    require(selectionSetConverter == null || nodeSelectionSetConverter != null) {
        "A selection converter needs a node selection converter for node lookups that share a loader"
    }
    val schema = schemas.loweredSchema
    val supplied =
        nodeResolverExecutors.associate { (typeName, executor) ->
            val type = schema.requireType(typeName) as ViaductSchema.Object
            val isBatching = typeName in batchingNodeTypes

            suspend fun invokeExecutor(
                id: String,
                selections: EngineSelectionSet,
                executorContext: EngineExecutionContext,
                adapterContext: EngineExecutionContext,
                demand: SelectionForest,
            ): ResolverOutputData? {
                if (
                    executor.isSelective &&
                    selections.selections().all { selection -> selection.fieldName == "id" }
                ) {
                    return ResolvedEngineObjectData(
                        requireNotNull(fullSchema.schema.getObjectType(typeName)),
                        emptyMap(),
                    )
                }
                val selector = NodeResolverExecutor.Selector(id, selections)
                val output =
                    executor.resolve(listOf(selector), executorContext)[selector]
                        ?: Result.failure(
                            IllegalStateException(
                                "Node executor $typeName omitted its selector",
                            ),
                        )
                return output.fold(
                    onSuccess = {
                        val adapted = if (outputAdapter != null) outputAdapter.adapt(it, fullSchema.schema.getObjectType(typeName), demand, adapterContext) else it
                        val value = adapted.rootFieldReferenceDataOrNull() ?: adapted
                        when (value) {
                            null, is EngineErrorData, is RootFieldReferenceData -> value
                            is EngineObjectData.Sync -> {
                                require(value.schemaType(schema) == type) {
                                    "Node executor $typeName returned ${value.type.name}"
                                }
                                value
                            }
                            else -> error("Node executor $typeName returned a non-object value")
                        }
                    },
                    onFailure = EngineErrorData::of,
                )
            }
            type to
                if (executor.isSelective) {
                    selectiveNodeResolverOf { id, selections, resolutionContext ->
                        val executorContext = Runtime2EngineExecutionContext(contextForInvocation(resolutionContext), schemas, resolutionContext, selectionForestFactory)
                        invokeExecutor(
                            id,
                            if (executorContext.sharesNodeLookups(isBatching, executor.metadata)) {
                                nodeSelectionSetConverter?.invoke(selections, type, contextForInvocation(resolutionContext))
                                    ?: selections.toNodeSelectionSet(type, fullSchema)
                            } else {
                                selectionSetConverter?.invoke(selections, type, contextForInvocation(resolutionContext))
                                    ?: selections.toEngineSelectionSet(type, fullSchema)
                            },
                            executorContext,
                            contextForInvocation(resolutionContext),
                            selections,
                        )
                    }
                } else {
                    nodeResolverOf { id, resolutionContext ->
                        invokeExecutor(
                            id,
                            contextForInvocation(resolutionContext).engineSelectionSetFactory.engineSelectionSet(
                                typeName,
                                "id",
                                emptyMap(),
                            ),
                            Runtime2EngineExecutionContext(
                                contextForInvocation(resolutionContext),
                                schemas,
                                resolutionContext,
                                selectionForestFactory,
                            ),
                            contextForInvocation(resolutionContext),
                            selectionForestOf(),
                        )
                    }
                }
        }
    return supplied
}

private fun Pair<String, String>.render(): String = "$first.$second"

internal fun validateExecutorRegistrations(
    fieldResolverExecutors: List<Pair<Coordinate, FieldResolverExecutor>>,
    nodeResolverExecutors: List<Pair<String, NodeResolverExecutor>>,
) {
    require(fieldResolverExecutors.map { it.first }.toSet().size == fieldResolverExecutors.size) {
        "Runtime2 requires unique field executor coordinates"
    }
    require(nodeResolverExecutors.map { it.first }.toSet().size == nodeResolverExecutors.size) {
        "Runtime2 requires unique node executor types"
    }
    fieldResolverExecutors.forEach { (coordinate, executor) ->
        if (executor.isBatching) TODO("Runtime2 does not support batching field executor ${coordinate.render()}")
    }
    nodeResolverExecutors.forEach { (typeName, executor) ->
        if (executor.isBatching) TODO("Runtime2 does not support batching node executor $typeName")
    }
}
