package viaduct.engine.runtime.execution

import graphql.GraphQLContext
import graphql.TrivialDataFetcher
import graphql.collect.ImmutableMapWithNullValues
import graphql.execution.CoercedVariables
import graphql.execution.DataFetcherResult
import graphql.execution.ExecutionContext
import graphql.execution.ExecutionStepInfo
import graphql.execution.ExecutionStepInfoFactory
import graphql.execution.ExecutionStrategyParameters
import graphql.execution.MergedField
import graphql.execution.NormalizedVariables
import graphql.execution.RawVariables
import graphql.execution.ResultPath
import graphql.execution.ValuesResolver
import graphql.execution.directives.QueryDirectivesImpl
import graphql.execution.instrumentation.parameters.InstrumentationFieldFetchParameters
import graphql.introspection.Introspection.TypeNameMetaFieldDef
import graphql.language.SelectionSet as GJSelectionSet
import graphql.language.VariableDefinition
import graphql.normalized.ExecutableNormalizedField
import graphql.schema.DataFetcher
import graphql.schema.DataFetchingEnvironment
import graphql.schema.DataFetchingEnvironmentImpl
import graphql.schema.DataFetchingFieldSelectionSetImpl
import graphql.schema.FieldCoordinates
import graphql.schema.GraphQLCodeRegistry
import graphql.schema.GraphQLCompositeType
import graphql.schema.GraphQLFieldDefinition
import graphql.schema.GraphQLNamedType
import graphql.schema.GraphQLObjectType
import graphql.schema.GraphQLOutputType
import graphql.schema.GraphQLTypeUtil
import graphql.schema.LightDataFetcher
import graphql.util.FpKit
import java.util.Locale
import java.util.concurrent.CompletionStage
import java.util.function.Supplier
import viaduct.deferred.asDeferred
import viaduct.engine.api.EngineExecutionContext
import viaduct.engine.api.EngineObjectData
import viaduct.engine.api.EngineSelectionSet
import viaduct.engine.api.ParentManagedValue
import viaduct.engine.api.ParentSuppliedValue
import viaduct.engine.api.RequiredSelectionSet
import viaduct.engine.api.ResolutionPolicy
import viaduct.engine.api.StandardResolutionValue
import viaduct.engine.api.VariablesResolver
import viaduct.engine.api.gj
import viaduct.engine.api.instrumentation.resolver.ResolverInstrumentationContext
import viaduct.engine.runtime.EngineExecutionContextExtensions.copy
import viaduct.engine.runtime.EngineExecutionContextExtensions.dispatcherRegistry
import viaduct.engine.runtime.EngineExecutionContextExtensions.fieldRssOriginFilteringKillSwitchEnabled
import viaduct.engine.runtime.EngineExecutionContextExtensions.incrementalExecutionEnabled
import viaduct.engine.runtime.EngineExecutionContextExtensions.matResolutionEnabled
import viaduct.engine.runtime.EngineResultLocalContext
import viaduct.engine.runtime.FetchedValueWithExtensions
import viaduct.engine.runtime.MatSource
import viaduct.engine.runtime.NodeEngineObjectDataImpl
import viaduct.engine.runtime.ObjectEngineResultImpl
import viaduct.engine.runtime.SyncEngineObjectDataFactory
import viaduct.engine.runtime.Value
import viaduct.engine.runtime.exceptions.FieldFetchingException
import viaduct.engine.runtime.observability.ExecutionObservabilityContext
import viaduct.engine.runtime.result.ObjectEngineResult
import viaduct.graphql.utils.ParsedSelections

internal fun CollectedField.oerKey(arguments: Map<String, Any?>): ObjectEngineResult.Key =
    ObjectEngineResult.Key(
        name = fieldName,
        alias = alias,
        arguments = arguments,
    )

object FieldExecutionHelpers {
    val executionStepInfoFactory = ExecutionStepInfoFactory()

    fun coordinateOfField(
        parameters: ExecutionParameters,
        field: CollectedField
    ): FieldCoordinates {
        val objectType = parameters.executionStepInfo.objectType
        val fieldName = field.fieldName
        return (objectType.name to fieldName).gj
    }

    /** Identifies `__typename` and Node IDs the engine already holds that need no field resolver or access check. */
    internal fun isEngineManagedField(
        parameters: ExecutionParameters,
        field: CollectedField,
    ): Boolean =
        field.fieldName == TypeNameMetaFieldDef.name ||
            (field.fieldName == "id" && canCompleteNodeIdEarly(parameters))

    /** Checks whether the engine already has this node's ID and the field has no resolver or access checker. */
    private fun canCompleteNodeIdEarly(parameters: ExecutionParameters): Boolean {
        val objectResult = parameters.currentObjectEngineResult
        val objectType = objectResult.type

        // An id on a type that does not implement Node has no special meaning to the engine.
        if (objectType.interfaces.none { it.name == "Node" }) return false

        // The ID must already be stored on the node reference or in the ledger that tracks its fetched fields.
        val ledger = objectResult.matSource as? MatSource.Ledger
        if (parameters.source !is NodeEngineObjectDataImpl && ledger?.rootNodeId == null) return false

        val registry = parameters.engineExecutionContext.dispatcherRegistry
        // A resolver registered for id can return its own value or fail.
        if (registry.getFieldResolverDispatcher(objectType.name, "id") != null) return false

        // A field access check can deny access to the ID even when the value is available.
        if (registry.getFieldCheckerDispatcher(objectType.name, "id") != null) return false

        return true
    }

    /** Prepares a selected data fetcher and its instrumentation parameters. */
    internal fun prepareFieldDataFetcher(
        parameters: ExecutionParameters,
        dataFetchingEnvironmentProvider: Supplier<DataFetchingEnvironment>,
        dataFetcher: DataFetcher<*>,
    ): FieldDataFetcher {
        val fieldDefinition = parameters.executionStepInfo.fieldDefinition
        return FieldDataFetcher(
            fieldDefinition = fieldDefinition,
            dataFetcher = dataFetcher,
            instrumentationParameters = InstrumentationFieldFetchParameters(
                parameters.executionContextWithLocalContext,
                dataFetchingEnvironmentProvider,
                parameters.gjParameters,
                dataFetcher is TrivialDataFetcher<*>,
            ),
        )
    }

    /** Applies field instrumentation to the data fetcher. */
    internal fun instrumentDataFetcher(
        parameters: ExecutionParameters,
        fieldDataFetcher: FieldDataFetcher,
    ): DataFetcher<*> =
        parameters.instrumentation.instrumentDataFetcher(
            fieldDataFetcher.dataFetcher,
            fieldDataFetcher.instrumentationParameters,
            parameters.executionContext.instrumentationState,
        )

    /** Executes [dataFetcher] and wraps its result or failure in a [Value]. */
    internal fun executeDataFetcher(
        parameters: ExecutionParameters,
        fieldDefinition: GraphQLFieldDefinition,
        dataFetchingEnvironment: Supplier<DataFetchingEnvironment>,
        dataFetcher: DataFetcher<*>,
    ): Value<Any?> =
        try {
            if (dataFetcher is LightDataFetcher) {
                dataFetcher.get(fieldDefinition, parameters.source, dataFetchingEnvironment)
            } else {
                dataFetcher.get(dataFetchingEnvironment.get())
            }.let {
                if (it is CompletionStage<*>) {
                    Value.fromDeferred(it.asDeferred())
                } else {
                    Value.fromValue(it)
                }
            }
        } catch (e: Exception) {
            Value.fromThrowable(e)
        }

    /** Converts a data fetcher result or failure into a fetched-value [Value]. */
    internal fun dataFetcherResultToValue(
        field: CollectedField,
        parameters: ExecutionParameters,
        value: Any?,
        error: Throwable?,
    ): Value<FetchedValueWithExtensions> {
        if (error != null) {
            return Value.fromThrowable(
                FieldFetchingException.wrapWithPathAndLocation(
                    error,
                    parameters.path,
                    field.sourceLocation,
                )
            )
        }

        return Value.fromValue(toFetchedValueOrThrow(parameters, value))
    }

    /** Converts [result] into a [FetchedValueWithExtensions]. */
    internal fun toFetchedValueOrThrow(
        parameters: ExecutionParameters,
        result: Any?,
    ): FetchedValueWithExtensions {
        check(result !is FetchedValueWithExtensions) {
            "Result is already a FetchedValueWithExtensions - this indicates a double-wrapping bug"
        }
        if (result !is DataFetcherResult<*>) {
            return FetchedValueWithExtensions(
                parameters.executionContext.valueUnboxer.unbox(result),
                mutableListOf(),
                parameters.localContext,
                emptyMap(),
            )
        }
        val localContext = result.localContext?.let { result.compositeLocalContext }
            ?: parameters.localContext
        val value = parameters.executionContext.valueUnboxer.unbox(result.data)
        return FetchedValueWithExtensions(value, result.errors, localContext, result.extensions ?: emptyMap())
    }

    /** Returns the underlying value and effective resolution policy for [data]. */
    internal fun unwrapResolutionValue(
        data: Any?,
        resolutionPolicy: ResolutionPolicy,
    ): UnwrappedResolutionValue =
        when (data) {
            is ParentManagedValue -> UnwrappedResolutionValue(data.value, ResolutionPolicy.PARENT_MANAGED)
            is StandardResolutionValue -> UnwrappedResolutionValue(data.value, ResolutionPolicy.STANDARD)
            is ParentSuppliedValue -> UnwrappedResolutionValue(data.value, ResolutionPolicy.STANDARD)
            else -> UnwrappedResolutionValue(data, resolutionPolicy)
        }

    /**
     * Returns a copy of [originalField] for rerunning its resolver with [selectionSet].
     *
     * The original field still contains the child selections from its first run. A materialization
     * may request different child fields, so this updates both stored forms of those selections
     * while preserving argument and directive values from the original variable scope.
     */
    internal fun withMaterializationSelectionSet(
        originalField: CollectedField,
        originalParameters: ExecutionParameters,
        selectionSet: QueryPlan.SelectionSet,
    ): CollectedField {
        val astSelectionSet = materializationSelectionSet(
            originalParameters.executionStepInfo.fieldDefinition.type,
            selectionSet,
        )
        val fieldWithResolvedVariables = VariableInliner(originalParameters).shallowInline(originalField)
        val occurrences = fieldWithResolvedVariables.occurrences.map { details ->
            details.copy(
                field = details.field.copy(
                    selectionSet = selectionSet,
                    field = details.field.field.transform { it.selectionSet(astSelectionSet) },
                ),
            )
        }
        return fieldWithResolvedVariables.withOccurrences(occurrences)
    }

    internal fun materializationSelectionSet(
        fieldType: GraphQLOutputType,
        selectionSet: QueryPlan.SelectionSet,
    ): GJSelectionSet = selectionSet.toAstSelectionSet(GraphQLTypeUtil.unwrapAll(fieldType).name)

    internal fun toMaterializedObjectData(
        parameters: ExecutionParameters,
        data: Any?,
        memberIndices: List<Int> = emptyList(),
    ): EngineObjectData? =
        when (
            val effectiveData =
                memberSource(
                    unwrapResolutionValue(data, ResolutionPolicy.STANDARD).value,
                    memberIndices,
                    parameters,
                )
        ) {
            null -> null
            is EngineObjectData -> effectiveData
            else ->
                throw materializationException(
                    "materialization for ${parameters.fieldCoordinate()} returned " +
                        "${effectiveData::class.simpleName} instead of EngineObjectData",
                    parameters,
                )
        }

    private fun memberSource(
        source: Any?,
        memberIndices: List<Int>,
        parameters: ExecutionParameters,
    ): Any? {
        var current = source
        for (index in memberIndices) {
            if (current == null) return null
            val values =
                when (current) {
                    is List<*> -> current
                    is Iterable<*> -> current.toList()
                    else -> throw materializationException(
                        "materialization for ${parameters.fieldCoordinate()} returned " +
                            "${current::class.simpleName} instead of Iterable",
                        parameters,
                    )
                }
            if (index >= values.size) {
                throw materializationException(
                    "materialization for ${parameters.fieldCoordinate()} returned " +
                        "${values.size} items, expected index $index",
                    parameters,
                )
            }
            val item = toFetchedValueOrThrow(parameters, values[index])
            parameters.errorAccumulator.addAll(item.errors)
            current = unwrapResolutionValue(item.fetchedValue, ResolutionPolicy.STANDARD).value
        }
        return current
    }

    private fun ExecutionParameters.fieldCoordinate(): String = "${executionStepInfo.objectType.name}.${executionStepInfo.fieldDefinition.name}"

    /**
     * Builds the key for the [ObjectEngineResultImpl] for a given field.
     *
     * @param field The field for which to build the key.
     * @return The constructed key.
     */
    fun buildOERKeyForField(
        parameters: ExecutionParameters,
        field: CollectedField
    ): ObjectEngineResult.Key = field.oerKey(parameters.executionStepInfo.arguments)

    internal fun engineSelectionSet(ctx: EngineExecutionContext): EngineSelectionSet? = engineSelectionSet(ctx.executionHandle!!.asExecutionParameters(), ctx)

    internal fun engineSelectionSet(parameters: ExecutionParameters): EngineSelectionSet? = engineSelectionSet(parameters, parameters.engineExecutionContext)

    internal fun engineSelectionSet(
        parameters: ExecutionParameters,
        projectionType: GraphQLCompositeType,
        selectionSet: QueryPlan.SelectionSet,
        fragments: QueryPlan.Fragments,
        queryPlan: QueryPlan = parameters.queryPlan,
    ): EngineSelectionSet =
        ExecutionSelectionSet.create(
            schema = parameters.engineExecutionContext.activeSchema,
            typeName = projectionType.name,
            selectionSet = selectionSet,
            fragments = fragments,
            variables = parameters.coercedVariables.toMap(),
            graphQLContext = parameters.executionContext.graphQLContext,
            locale = parameters.executionContext.locale,
            queryPlan = queryPlan,
            fieldRssOriginFilteringKillSwitchEnabled =
                parameters.engineExecutionContext.fieldRssOriginFilteringKillSwitchEnabled,
            collectFields = parameters.constants.collectFields,
        )

    private fun engineSelectionSet(
        parameters: ExecutionParameters,
        engineExecutionContext: EngineExecutionContext,
    ): EngineSelectionSet? {
        val field = requireNotNull(parameters.field)

        if (engineExecutionContext.matResolutionEnabled) {
            val projectionType =
                GraphQLTypeUtil.unwrapAll(parameters.executionStepInfo.fieldDefinition.type)
                    as? GraphQLCompositeType
                    ?: return null
            return engineSelectionSet(
                parameters,
                projectionType,
                field.selectionSet ?: QueryPlan.SelectionSet.empty(projectionType),
                parameters.queryPlan.fragments,
                parameters.queryPlan,
            )
        }

        val unwrappedType = GraphQLTypeUtil.unwrapAll(parameters.executionStepInfo.type)
        if (unwrappedType !is GraphQLCompositeType) return null
        val typeName = (unwrappedType as GraphQLNamedType).name

        val selections = field.mergedField.fields.mapNotNull { it.selectionSet }
            .flatMap { it.selections }
            .let(::GJSelectionSet)
        val fieldScope = engineExecutionContext.fieldScope
        val variables = fieldScope.variables.ifEmpty { parameters.coercedVariables.toMap() }
        return engineExecutionContext.engineSelectionSetFactory.engineSelectionSet(
            ParsedSelections(
                typeName,
                selections,
                fieldScope.fragments,
            ),
            variables,
        )
    }

    /**
     * Builds a DataFetchingEnvironment for the given field execution.
     *
     * IMPORTANT: This creates a context-sensitive environment where fragments and variables
     * are set based on the current execution depth:
     * - During root operation execution: uses operation's fragments/variables from client query
     * - During child plan execution (RSS/variables resolver): uses child plan's fragments/variables
     *
     * This ensures code always has the correct execution context, whether resolving the root query
     * or executing a required selection set.
     */
    fun buildDataFetchingEnvironment(
        parameters: ExecutionParameters,
        field: CollectedField,
        currentOER: ObjectEngineResultImpl,
    ): DataFetchingEnvironment {
        val mergedField = checkNotNull(field.mergedField) {
            "FieldExecutionHelpers.buildDataFetchingEnvironment requires a merged field"
        }
        val fieldDef = parameters.executionStepInfo.fieldDefinition
        val execStepInfoSupplier = { parameters.executionStepInfo }
        val argumentValuesSupplier = { parameters.executionStepInfo.arguments }
        val normalizedFieldSupplier = getNormalizedField(parameters.executionContext, parameters.gjParameters, execStepInfoSupplier)
        val normalizedVariableValuesSupplier = {
            // ViaductExecutionStrategy does not use NormalizedVariables, though the GJ interface requires them.
            NormalizedVariables.emptyVariables()
        }
        val fieldCollector = DataFetchingFieldSelectionSetImpl.newCollector(
            parameters.graphQLSchema,
            fieldDef.type,
            normalizedFieldSupplier,
        )
        val queryDirectives = QueryDirectivesImpl(
            mergedField,
            parameters.graphQLSchema,
            parameters.coercedVariables,
            normalizedVariableValuesSupplier,
            parameters.executionContext.graphQLContext,
            parameters.executionContext.locale
        )
        val fieldResolverMetadata = field.collectedFieldMetadata?.resolvedByCoordinate?.let {
            parameters.engineExecutionContext.dispatcherRegistry.getFieldResolverDispatcher(it.first, it.second)?.resolverMetadata
        }
        val localContext = parameters.localContext.let { ctx ->
            // update the context with either a new EngineResultLocalContext or update the existing one
            ctx.get<EngineResultLocalContext>().let { extant ->
                ctx.addOrUpdate(
                    // if the context is already set, just update the currentOER
                    extant?.copy(
                        currentObjectEngineResult = currentOER,
                        queryEngineResult = parameters.queryEngineResult,
                        rootEngineResult = parameters.rootEngineResult,
                    ) ?: EngineResultLocalContext(
                        // otherwise create it
                        currentObjectEngineResult = currentOER,
                        queryEngineResult = parameters.queryEngineResult,
                        rootEngineResult = parameters.rootEngineResult,
                        executionStrategyParams = parameters.gjParameters,
                        executionContext = parameters.executionContext,
                    ),
                    ExecutionObservabilityContext(
                        resolverMetadata = fieldResolverMetadata,
                        attribution = parameters.queryPlan.attribution
                    )
                )
            }
        }

        val dfe = DataFetchingEnvironmentImpl.newDataFetchingEnvironment(parameters.executionContext)
            .source(parameters.source)
            .localContext(localContext)
            .arguments(argumentValuesSupplier)
            .fieldDefinition(fieldDef)
            .mergedField(mergedField)
            .fieldType(fieldDef.type)
            .executionStepInfo(execStepInfoSupplier)
            .parentType(currentOER.type)
            .selectionSet(fieldCollector)
            .queryDirectives(queryDirectives)
            .build()

        // Give the DFE its own EEC copy so the wrapper can point back at this DFE
        // without mutating the ExecutionParameters-owned context.
        val updatedEngineExecCtx = parameters.engineExecutionContext.copy()
        return ViaductDataFetchingEnvironmentImpl(dfe, updatedEngineExecCtx)
    }

    internal fun findRssQueryPlan(
        rss: RequiredSelectionSet,
        engineExecutionContext: EngineExecutionContext,
    ): QueryPlan = findRssQueryPlan(rss.id, engineExecutionContext.executionHandle!!.asExecutionParameters())

    internal fun findRssQueryPlan(
        requiredSelectionSetId: RequiredSelectionSet.Id,
        executionParameters: ExecutionParameters,
    ): QueryPlan =
        checkNotNull(executionParameters.queryPlanIndex.find(requiredSelectionSetId)) {
            "Missing QueryPlan for RequiredSelectionSet $requiredSelectionSetId"
        }

    fun createExecutionStepInfo(
        codeRegistry: GraphQLCodeRegistry,
        executionContext: ExecutionContext,
        coercedVariables: CoercedVariables,
        field: MergedField,
        path: ResultPath,
        parentExecutionStepInfo: ExecutionStepInfo,
        fieldDefinition: GraphQLFieldDefinition,
        fieldContainer: GraphQLObjectType?,
    ): ExecutionStepInfo {
        val fieldType = fieldDefinition.type
        val arguments: Supplier<ImmutableMapWithNullValues<String, Any>> =
            if (fieldDefinition.arguments.isEmpty()) {
                Supplier { ImmutableMapWithNullValues.emptyMap() }
            } else {
                getArgumentValues(
                    codeRegistry,
                    executionContext,
                    coercedVariables,
                    fieldDefinition,
                    field,
                )
            }

        return ExecutionStepInfo.newExecutionStepInfo()
            .type(fieldType)
            .fieldDefinition(fieldDefinition)
            .fieldContainer(fieldContainer)
            .field(field)
            .path(path)
            .parentInfo(parentExecutionStepInfo)
            .arguments(arguments)
            .build()
    }

    internal fun resolveFieldArguments(
        codeRegistry: GraphQLCodeRegistry,
        fieldDefinition: GraphQLFieldDefinition,
        field: MergedField,
        coercedVariables: CoercedVariables,
        graphQLContext: GraphQLContext,
        locale: Locale,
    ): ImmutableMapWithNullValues<String, Any> =
        if (fieldDefinition.arguments.isEmpty()) {
            ImmutableMapWithNullValues.emptyMap()
        } else {
            ImmutableMapWithNullValues.copyOf(
                ValuesResolver.getArgumentValues(
                    codeRegistry,
                    fieldDefinition.arguments,
                    field.arguments,
                    coercedVariables,
                    graphQLContext,
                    locale,
                )
            )
        }

    private fun getArgumentValues(
        codeRegistry: GraphQLCodeRegistry,
        executionContext: ExecutionContext,
        coercedVariables: CoercedVariables,
        fieldDefinition: GraphQLFieldDefinition,
        field: MergedField,
    ): Supplier<ImmutableMapWithNullValues<String, Any>> =
        FpKit.intraThreadMemoize {
            resolveFieldArguments(
                codeRegistry,
                fieldDefinition,
                field,
                coercedVariables,
                executionContext.graphQLContext,
                executionContext.locale,
            )
        }

    private fun getNormalizedField(
        executionContext: ExecutionContext,
        parameters: ExecutionStrategyParameters,
        executionStepInfo: Supplier<ExecutionStepInfo>
    ): Supplier<ExecutableNormalizedField> {
        val normalizedQuery = executionContext.normalizedQueryTree
        return FpKit.intraThreadMemoize {
            normalizedQuery.get().getNormalizedField(
                parameters.field,
                executionStepInfo.get().objectType,
                executionStepInfo.get().path
            )
        }
    }

    /**
     * Run [CollectFields] or [CollectSubfields] for the current object scope.
     * @param objectType the current concrete object
     * @param parameters the ExecutionParameters that contains the selection set and
     * variables to be collected
     */
    fun collectFields(
        objectType: GraphQLObjectType,
        parameters: ExecutionParameters
    ): CollectFields.Result {
        val incrementalExecutionEnabled = parameters.engineExecutionContext.incrementalExecutionEnabled
        // The current field owns these selections even when @parent restores an ancestor's origin.
        val parentField = parameters.field
        return if (incrementalExecutionEnabled && parameters.executionOrigin is ExecutionOrigin.ObjectTraversal && parentField != null) {
            val collectSubfields = if (parameters.coercedVariables === parameters.executionContext.coercedVariables) {
                parameters.constants.cachedCollectSubfields
            } else {
                parameters.constants.defaultCollectSubfields
            }
            collectSubfields(
                schema = parameters.engineExecutionContext.activeSchema,
                objectType = objectType,
                fields = parentField.occurrences,
                variables = parameters.coercedVariables,
                fragments = parameters.queryPlan.fragments,
                fieldRssOriginFilteringKillSwitchEnabled = parameters.engineExecutionContext.fieldRssOriginFilteringKillSwitchEnabled,
                incrementalExecutionEnabled = incrementalExecutionEnabled,
            )
        } else {
            parameters.constants.collectFields(
                parameters.engineExecutionContext.activeSchema,
                parameters.selectionSet,
                parameters.coercedVariables,
                objectType,
                parameters.queryPlan.fragments,
                fieldRssOriginFilteringKillSwitchEnabled = parameters.engineExecutionContext.fieldRssOriginFilteringKillSwitchEnabled,
                incrementalExecutionEnabled = incrementalExecutionEnabled,
                deferUsage = null,
            )
        }
    }

    /**
     * Resolves variables for a [QueryPlan].
     */
    suspend fun resolveVariables(
        plan: QueryPlan,
        arguments: Map<String, Any?>,
        currentEngineData: ObjectEngineResult,
        queryEngineData: ObjectEngineResult,
        engineExecutionContext: EngineExecutionContext,
        graphQLContext: GraphQLContext,
        locale: Locale,
        instrumentationContext: ResolverInstrumentationContext? = null,
    ): CoercedVariables =
        resolveVariables(
            variableDefinitions = plan.variableDefinitions,
            variablesResolvers = plan.variablesResolvers,
            arguments = arguments,
            currentEngineData = currentEngineData,
            queryEngineData = queryEngineData,
            engineExecutionContext = engineExecutionContext,
            graphQLContext = graphQLContext,
            locale = locale,
            instrumentationContext = instrumentationContext,
        )

    suspend fun resolveQueryPlanVariables(
        plan: QueryPlan,
        arguments: Map<String, Any?>,
        currentEngineData: ObjectEngineResult,
        queryEngineData: ObjectEngineResult,
        engineExecutionContext: EngineExecutionContext,
        graphQLContext: GraphQLContext,
        locale: Locale,
    ): CoercedVariables =
        resolveVariables(
            plan,
            arguments,
            currentEngineData,
            queryEngineData,
            engineExecutionContext,
            graphQLContext,
            locale,
        )

    suspend fun resolveRSSVariables(
        arguments: Map<String, Any?>,
        currentEngineData: ObjectEngineResult,
        queryEngineData: ObjectEngineResult,
        engineExecutionContext: EngineExecutionContext,
        graphQLContext: GraphQLContext,
        locale: Locale,
        queryPlan: QueryPlan,
    ): CoercedVariables =
        resolveVariables(
            queryPlan,
            arguments,
            currentEngineData,
            queryEngineData,
            engineExecutionContext,
            graphQLContext,
            locale,
        )

    /**
     * Recursively resolve all values in the provided [variablesResolvers].
     * If any resolver in [variablesResolvers] depends on engine data, then this will return
     * after the dependee data have resolved.
     */
    private suspend fun resolveVariables(
        variableDefinitions: List<VariableDefinition>,
        variablesResolvers: List<VariablesResolver>,
        arguments: Map<String, Any?>,
        currentEngineData: ObjectEngineResult,
        queryEngineData: ObjectEngineResult,
        engineExecutionContext: EngineExecutionContext,
        graphQLContext: GraphQLContext,
        locale: Locale,
        instrumentationContext: ResolverInstrumentationContext? = null,
    ): CoercedVariables =
        variablesResolvers.fold(emptyMap<String, Any?>()) { acc, vr ->
            val variablesData: EngineObjectData.Sync = vr.requiredSelectionSet?.let { vrss ->
                val childPlan = findRssQueryPlan(vrss, engineExecutionContext)
                // VariablesResolvers may have required selection sets which have their own variables resolvers.
                // Recursively resolve them
                val innerVariables = resolveVariables(
                    childPlan,
                    arguments,
                    currentEngineData,
                    queryEngineData,
                    engineExecutionContext,
                    graphQLContext,
                    locale,
                    instrumentationContext,
                )
                val vss = engineExecutionContext.engineSelectionSetFactory.engineSelectionSet(
                    vrss.selections,
                    variables = innerVariables.toMap()
                )

                val engineResult = if (vrss.selections.typeName == engineExecutionContext.fullSchema.schema.queryType.name) {
                    queryEngineData
                } else {
                    assert(currentEngineData.type.name == vrss.selections.typeName) {
                        "Expected current engine data type to match variable resolver selection set type `${vrss.selections.typeName}`, but instead found `${currentEngineData.type.name}`"
                    }
                    currentEngineData
                }
                SyncEngineObjectDataFactory.resolve(
                    engineResult,
                    "missing from variable RSS",
                    vss,
                    skipAccessCheck = vrss.forChecker,
                    instrumentationContext = instrumentationContext,
                )
            } ?: SyncEngineObjectDataFactory.resolve(
                currentEngineData,
                "missing from variable RSS",
                instrumentationContext = instrumentationContext,
            )

            val resolved = vr.resolve(VariablesResolver.ResolveCtx(variablesData, arguments), engineExecutionContext)
            acc + resolved
        }.let {
            ValuesResolver.coerceVariableValues(
                engineExecutionContext.fullSchema.schema,
                variableDefinitions,
                RawVariables(it),
                graphQLContext,
                locale
            )
        }
}

/** Holds a data fetcher and the metadata needed to execute and instrument it. */
internal data class FieldDataFetcher(
    val fieldDefinition: GraphQLFieldDefinition,
    val dataFetcher: DataFetcher<*>,
    val instrumentationParameters: InstrumentationFieldFetchParameters,
)

/** Holds an unwrapped resolver value and its effective resolution policy. */
internal data class UnwrappedResolutionValue(
    val value: Any?,
    val resolutionPolicy: ResolutionPolicy,
)
