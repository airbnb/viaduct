@file:OptIn(ExperimentalCoroutinesApi::class)
@file:Suppress("DEPRECATION")

package viaduct.engine.runtime.execution

import graphql.execution.DataFetcherExceptionHandler
import graphql.execution.DataFetcherExceptionHandlerParameters
import graphql.execution.DataFetcherExceptionHandlerResult
import graphql.execution.ResultPath
import graphql.execution.SimpleDataFetcherExceptionHandler
import graphql.execution.instrumentation.InstrumentationContext
import graphql.execution.instrumentation.SimpleInstrumentationContext.nonNullCtx
import graphql.execution.instrumentation.parameters.InstrumentationExecutionStrategyParameters
import graphql.execution.instrumentation.parameters.InstrumentationFieldCompleteParameters
import graphql.language.OperationDefinition
import graphql.schema.DataFetchingEnvironment
import graphql.schema.GraphQLEnumType
import graphql.schema.GraphQLScalarType
import graphql.schema.GraphQLTypeUtil
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import viaduct.deferred.asDeferred
import viaduct.engine.api.CheckerResult
import viaduct.engine.api.gj
import viaduct.engine.runtime.Cell
import viaduct.engine.runtime.EngineExecutionContextExtensions.incrementalExecutionEnabled
import viaduct.engine.runtime.FieldResolutionResult
import viaduct.engine.runtime.ObjectEngineResultImpl
import viaduct.engine.runtime.ObjectEngineResultImpl.Companion.ACCESS_CHECK_SLOT
import viaduct.engine.runtime.ObjectEngineResultImpl.Companion.RAW_VALUE_SLOT
import viaduct.engine.runtime.Value
import viaduct.engine.runtime.execution.CompletionErrors.FieldCompletionException
import viaduct.engine.runtime.execution.FieldExecutionHelpers.buildDataFetchingEnvironment
import viaduct.engine.runtime.execution.FieldExecutionHelpers.buildOERKeyForField
import viaduct.engine.runtime.execution.FieldExecutionHelpers.collectFields
import viaduct.engine.runtime.execution.FieldExecutionHelpers.executionStepInfoFactory
import viaduct.engine.runtime.execution.FieldExecutionHelpers.isEngineManagedField
import viaduct.engine.runtime.result.ObjectEngineResult
import viaduct.engine.runtime.validation.subscriptionDeferError
import viaduct.utils.slf4j.ifDebug
import viaduct.utils.slf4j.logger

/**
 * Core component of Viaduct's execution engine responsible for completing GraphQL field values by transforming raw
 * resolved data into the final output format according to the GraphQL schema (https://spec.graphql.org/draft/#sec-Value-Completion).
 *
 * The FieldCompleter handles the final phase of GraphQL execution by:
 * 1. Converting raw field values into their proper GraphQL types
 * 2. Validating non-null constraints
 * 3. Coercing scalar and enum values
 * 4. Recursively completing nested objects and lists
 * 5. Handling errors and null values according to GraphQL specification
 *
 * Key responsibilities:
 * - Object completion: Processes all fields in a GraphQL object type
 * - Type-specific completion: Handles different GraphQL types (scalars, enums, lists, objects)
 * - Null validation: Enforces non-null constraints defined in the schema
 * - Error propagation: Properly bubbles up errors while maintaining partial results
 * - Instrumentation: Provides hooks for monitoring the completion process
 *
 * The completion process follows these rules:
 * - Null values are validated against non-null type constraints
 * - Lists are completed by recursively completing each item
 * - Scalars and enums are coerced to their proper representation
 * - Objects trigger recursive completion of their selected fields
 * - Errors during completion preserve partial results where possible
 *
 * ## Testing
 *
 * This component is tested via conformance and integration testing:
 *
 * - **Conformance tests** ([ArbitraryConformanceTest], [NullBubblingConformanceTest]) - 13,000+ property-based
 *   test iterations validating GraphQL spec compliance against the graphql-java reference implementation
 * - **Feature tests** ([ViaductExecutionStrategyTest], [ExceptionsTest]) - Targeted tests for field merging,
 *   error handling, and execution strategy integration
 * - **Engine feature tests** (EngineFeatureTest framework) - Integration tests exercising the complete
 *   resolution→completion pipeline with resolvers, checkers, and real schemas
 *
 * @see FieldResolver Pairs with this class to form the complete execution pipeline
 * @see FieldCompletionResult Contains the completed field values and metadata
 * @see ObjectEngineResultImpl Holds the intermediate execution results being completed
 * @see NonNullableFieldValidator Enforces schema non-null constraints
 * @see Conformer Test fixture for conformance testing
 */
class FieldCompleter(
    private val dataFetcherExceptionHandler: DataFetcherExceptionHandler,
    private val airbnbBypassPolicyCheckDuringCompletion: Boolean,
) {
    companion object {
        private val log by logger()

        // Airbnb-only, temporary query directive that bypasses
        // access checker during completion for the annotated field.
        private const val AIRBNB_BYPASS_POLICY_CHECK_DIRECTIVE = "bypassPolicyCheck"
    }

    /**
     * Skips awaiting checker slots for checker RSS completion to avoid circular evaluation, and
     * for Airbnb's temporary `@bypassPolicyCheck` behavior.
     *
     * The directive is available only in trusted internal schemas. Client-facing Base and scoped
     * schemas omit its definition, so client operations cannot use this path.
     */
    private fun shouldBypassChecker(
        field: CollectedField,
        parameters: ExecutionParameters,
    ): Boolean =
        parameters.bypassChecksDuringCompletion ||
            (
                airbnbBypassPolicyCheckDuringCompletion &&
                    field.mergedField.singleField.hasDirective(AIRBNB_BYPASS_POLICY_CHECK_DIRECTIVE)
            )

    /**
     * Completes the selection set by completing each field.
     *
     * @param parameters The modern execution parameters.
     * @return A [Deferred] of [FieldCompletionResult] representing the completed fields.
     */
    fun completeObject(parameters: ExecutionParameters): Value<FieldCompletionResult> {
        val instrumentationParams = InstrumentationExecutionStrategyParameters(parameters.executionContextWithLocalContext, parameters.gjParameters)
        val ctxCompleteObject = nonNullCtx(
            parameters.instrumentation.beginCompleteObject(instrumentationParams, parameters.executionContext.instrumentationState)
        )
        val currentOER = parameters.currentObjectEngineResult
        val collected = collectFields(currentOER.type, parameters)
        val waitForAllObjectFields = shouldWaitForAllObjectFields(parameters, collected)

        val barrier = Value.fromDeferred(currentOER.lazyResolutionState).flatMap {
            if (waitForAllObjectFields && !currentOER.isResolvedToNull()) {
                Value.fromDeferred(currentOER.fieldResolutionState)
            } else {
                Value.fromValue(Unit)
            }
        }
        return barrier
            .thenCompose { _, throwable ->
                ctxCompleteObject.onDispatched()
                if (throwable != null) {
                    ctxCompleteObject.onCompletedNullable(null, throwable)
                    val field = checkNotNull(parameters.field)
                    val dataFetchingEnvironmentProvider = { buildDataFetchingEnvironment(parameters, field, currentOER) }
                    handleFetchingException(dataFetchingEnvironmentProvider, throwable)
                        .flatMap {
                            val err = FieldCompletionException(throwable, it.errors)
                            parameters.errorAccumulator += it.errors
                            Value.fromThrowable(err)
                        }
                } else if (currentOER.isResolvedToNull()) {
                    ctxCompleteObject.onCompletedNullable(null, null)
                    completeValueForNull(parameters)
                } else {
                    val defer = collected.enabledDefer
                    if (defer != null && parameters.executionContext.operationDefinition.operation == OperationDefinition.Operation.SUBSCRIPTION) {
                        val deferError = subscriptionDeferError(defer, parameters.path)
                        parameters.errorAccumulator.add(deferError)
                        val exception = FieldCompletionException(listOf(deferError))
                        ctxCompleteObject.onCompletedNullable(null, exception)
                        return@thenCompose Value.fromThrowable(exception)
                    }
                    val collectedFields = collected.collectedFieldsMap
                    val completed = if (collected.requiresExecutionPlan(parameters.deferUsageSet)) {
                        val completionParameters = parameters.withNewDeferMap(
                            GetNewDeferMap(collected.newDeferUsages, parameters.path, parameters.deferMap)
                        )
                        executeExecutionPlan(completionParameters, BuildExecutionPlan(collectedFields, parameters.deferUsageSet))
                    } else {
                        // Every field belongs to the current group, so we can reuse the map and avoid plan allocations.
                        parameters.constants.fieldCompleter.completeCollectedFields(parameters, collectedFields)
                    }
                    completed.map { result ->
                        ctxCompleteObject.onCompleted(result.data, null)
                        FieldCompletionResult.obj(result.data, parameters, result.work)
                    }
                }
            }
    }

    /**
     * Decides whether object completion can wait for every field fetch on the object.
     * Otherwise, completion waits only for the fields needed by the current selection.
     */
    private fun shouldWaitForAllObjectFields(
        parameters: ExecutionParameters,
        collected: CollectFields.Result,
    ): Boolean {
        // Without incremental delivery, all selected fields go into the same payload.
        if (!parameters.engineExecutionContext.incrementalExecutionEnabled) return true

        // Plans can share an object. At a plan's entry point, wait only for the fields that plan selected.
        if (parameters.executionOrigin !is ExecutionOrigin.ObjectTraversal) return false

        // A deferred fragment can contain this object or some of its fields. Wait only for this payload's fields.
        if (parameters.deferUsageSet.isNotEmpty() || collected.newDeferUsages.isNotEmpty()) return false

        // Without @defer, the client operation can wait once for all the fields it selected.
        if (parameters.constants.waitForFieldsWithoutDefer && !parameters.isChildPlan) return true

        val objectTypeName = parameters.currentObjectEngineResult.type.name
        return collected.collectedFieldsMap.values.all { field ->
            // If any occurrence is deferred, let the execution plan decide which payload includes the field.
            if (field.occurrences.any { it.deferUsage != null }) return@all false

            // A non-null failure can make the object null, so start completion before the other fields finish.
            val fieldType = parameters.graphQLSchema.getFieldDefinition((objectTypeName to field.fieldName).gj).type
            !GraphQLTypeUtil.isNonNull(fieldType)
        }
    }

    /**
     * Completes the current fields and prepares tasks for deferred fields, as described in
     * Section 6.5, Executing an Execution Plan.
     */
    internal fun executeExecutionPlan(
        ctx: ExecutionParameters,
        executionPlan: ExecutionPlan,
    ): Value<ExecutionPlanResult> {
        val completion = ctx.constants.fieldCompleter.completeExecutionGroupFields(ctx, executionPlan.collectedFieldsMap)
        if (executionPlan.newCollectedFieldsMaps.isEmpty()) return completion

        return completion.map { completed ->
            val tasks = CollectExecutionGroups(ctx, executionPlan.newCollectedFieldsMaps)
            val groups = tasks.flatMap { it.deferredFragments }.toSet()
            completed.copy(work = Work(groups, tasks) + completed.work)
        }
    }

    /**
     * Completes the fields this object contributes to one payload. When the group can share a wait,
     * it completes `__typename` and eligible Node IDs first. Once they succeed, it waits for the group's fetches.
     */
    internal fun completeExecutionGroupFields(
        ctx: ExecutionParameters,
        collectedFieldsMap: CollectedFieldsMap,
    ): Value<ExecutionPlanResult> {
        if (!canWaitForGroupFetches(ctx, collectedFieldsMap)) return completeCollectedFields(ctx, collectedFieldsMap)

        val preparedFields = prepareGroupFields(ctx, collectedFieldsMap)
        val earlyCompletions = preparedFields.mapNotNull { it.earlyCompletion }
        return Value.waitAll(earlyCompletions).thenCompose { _, earlyCompletionFailure ->
            // An early completion failure can null the object, so skip the group wait.
            if (earlyCompletionFailure != null) return@thenCompose completePreparedGroupFields(ctx, preparedFields)

            // Each field's completion attaches any fetch error to that field's path in the response.
            Value.waitAll(preparedFields.map { it.fetchResult }).thenCompose { _, _ ->
                completePreparedGroupFields(ctx, preparedFields)
            }
        }
    }

    /** Checks whether the group can wait for its field fetches together after the engine-managed fields succeed. */
    private fun canWaitForGroupFetches(
        ctx: ExecutionParameters,
        collectedFieldsMap: CollectedFieldsMap,
    ): Boolean {
        // With fewer than two fields, there is nothing to batch.
        if (collectedFieldsMap.size < 2) return false

        val objectTypeName = ctx.currentObjectEngineResult.type.name
        for (field in collectedFieldsMap.values) {
            // The engine completes these fields and handles their failures before it waits for the group.
            if (isEngineManagedField(ctx, field)) continue

            val fieldDefinition = ctx.graphQLSchema.getFieldDefinition((objectTypeName to field.fieldName).gj)
            // A non-null field can make the object null before its siblings finish.
            if (GraphQLTypeUtil.isNonNull(fieldDefinition.type)) return false
        }

        // All remaining fields are nullable, so their failures can be handled after the group wait.
        return true
    }

    /** Gets each field's fetch result and starts completing the fields the engine manages. */
    private fun prepareGroupFields(
        ctx: ExecutionParameters,
        collectedFieldsMap: CollectedFieldsMap,
    ): List<PreparedGroupField> {
        val currentOER = ctx.currentObjectEngineResult
        val objectType = currentOER.type
        return collectedFieldsMap.values.map { field ->
            val parameters = ctx.forField(objectType, field)
            val key = buildOERKeyForField(parameters, field)
            val fetchResult = currentOER.getValue(key, RAW_VALUE_SLOT)
            val earlyCompletion = if (isEngineManagedField(ctx, field)) {
                completeField(ctx, field, parameters, key, fetchResult)
            } else {
                null
            }
            PreparedGroupField(field, parameters, key, fetchResult, earlyCompletion)
        }
    }

    /** Completes fields from their saved fetch results and reuses any completion already started. */
    private fun completePreparedGroupFields(
        ctx: ExecutionParameters,
        preparedFields: List<PreparedGroupField>,
    ): Value<ExecutionPlanResult> {
        val fieldValues = preparedFields.map { (field, parameters, key, fetchResult, earlyCompletion) ->
            field.responseKey to (earlyCompletion ?: completeField(ctx, field, parameters, key, fetchResult))
        }
        return assembleFieldResults(fieldValues)
    }

    private data class PreparedGroupField(
        val field: CollectedField,
        val parameters: ExecutionParameters,
        val key: ObjectEngineResult.Key,
        val fetchResult: Value<*>,
        val earlyCompletion: Value<FieldCompletionResult>?,
    )

    /**
     * Adapts Section 6.3.3, Executing Collected Fields: [FieldResolver] starts resolver calls separately,
     * so this returns their completed values in collection order, regardless of completion order.
     */
    internal fun completeCollectedFields(
        ctx: ExecutionParameters,
        collectedFieldsMap: CollectedFieldsMap,
    ): Value<ExecutionPlanResult> {
        val fieldValues = collectedFieldsMap.map { (responseName, field) ->
            responseName to completeField(ctx, field)
        }
        return assembleFieldResults(fieldValues)
    }

    /** Waits for field completion, then combines data and work for later payloads in the order the fields were collected. */
    private fun assembleFieldResults(fieldValues: List<Pair<String, Value<FieldCompletionResult>>>): Value<ExecutionPlanResult> =
        Value.waitAll(fieldValues.map { it.second }).map {
            ExecutionPlanResult.fromFieldResults(
                fieldValues.associate { (key, value) -> key to value.getCompleted() },
            )
        }

    internal fun completeField(
        ctx: ExecutionParameters,
        field: CollectedField,
    ): Value<FieldCompletionResult> {
        val currentOER = ctx.currentObjectEngineResult
        val fieldParameters = ctx.forField(currentOER.type, field)
        val fieldKey = buildOERKeyForField(fieldParameters, field)
        return completeField(ctx, field, fieldParameters, fieldKey, currentOER.getValue(fieldKey, RAW_VALUE_SLOT))
    }

    /** Completes a field using its existing fetch result and applies its access check when required. */
    private fun completeField(
        ctx: ExecutionParameters,
        field: CollectedField,
        fieldParameters: ExecutionParameters,
        fieldKey: ObjectEngineResult.Key,
        rawSlotValue: Value<*>,
    ): Value<FieldCompletionResult> {
        val unhandledFieldValue = combineValues(
            rawSlotValue,
            ctx.currentObjectEngineResult.getValue(fieldKey, ACCESS_CHECK_SLOT),
            shouldBypassChecker(field, ctx),
            field.fieldName,
            fieldParameters.path,
        )
        return completeField(field, fieldParameters, unhandledFieldValue)
    }

    /**
     * Combines the raw and access check values, bypassing the access check value if needed.
     * If the fetched raw value is exceptional, then discard the access check result and don't wait for it to complete.
     * If the raw value was successfully fetched and non-null, look for an access check error.
     */
    @Suppress("UNCHECKED_CAST")
    private fun combineValues(
        rawSlotValue: Value<*>,
        checkerSlotValue: Value<*>,
        bypassChecker: Boolean,
        fieldName: String,
        path: ResultPath
    ): Value<FieldResolutionResult> {
        val fieldResolutionResultValue = checkNotNull(rawSlotValue as? Value<FieldResolutionResult>) {
            "Expected raw slot to contain Value<FieldResolutionResult>, was ${rawSlotValue.javaClass}"
        }

        if (bypassChecker) {
            log.ifDebug {
                debug("[AccessCheck] Bypassing access check during completion for field '$fieldName' at path '$path'")
            }
        }
        // Return raw value immediately if bypassing check or checkerSlot value is null
        if (bypassChecker || checkerSlotValue == Value.nullValue) {
            return fieldResolutionResultValue
        }

        val checkerResultValue = checkNotNull(checkerSlotValue as? Value<out CheckerResult?>) {
            "Expected checker slot to contain Value<out CheckerResult>, was ${checkerSlotValue.javaClass}"
        }
        return fieldResolutionResultValue.flatMap outer@{ frr ->
            if (frr.errors.isNotEmpty()) return@outer fieldResolutionResultValue

            checkerResultValue.flatMap inner@{ checkerResult ->
                if (checkerResult?.asError == null) return@inner fieldResolutionResultValue

                // Null-resolved OERs (e.g. null root field refs) may have checkers that failed to
                // run and produced errors. Suppress these since they're irrelevant for a null value.
                val oer = frr.engineResult as? ObjectEngineResultImpl

                fun surfaceOrSuppress(): Value<FieldResolutionResult> =
                    if (oer?.isResolvedToNull() == true) {
                        fieldResolutionResultValue
                    } else {
                        Value.fromThrowable(checkerResult.asError!!.error)
                    }

                if (oer?.lazyResolutionState?.isCompleted == false) {
                    Value.fromDeferred(oer.lazyResolutionState).thenCompose { _, _ -> surfaceOrSuppress() }
                } else {
                    surfaceOrSuppress()
                }
            }
        }
    }

    /**
     * If this value is exceptional, converts it into a non-exceptional [FieldResolutionResult] and also surfaces
     * the original throwable as the second element of the pair so callers can forward it to instrumentation hooks.
     * When the value is non-exceptional the second element is null.
     */
    private fun Value<FieldResolutionResult>.handleExceptionWithCapture(
        params: ExecutionParameters,
        field: CollectedField,
    ): Value<Pair<FieldResolutionResult, Throwable?>> {
        return this.thenCompose { result, throwable ->
            if (throwable == null) {
                return@thenCompose Value.fromValue(checkNotNull(result) to null)
            }
            val dataFetchingEnvironmentProvider = { buildDataFetchingEnvironment(params, field, params.currentObjectEngineResult) }
            // Unwrap both concurrency wrappers (CompletionException from async paths) and Viaduct
            // wrappers (FieldFetchingException added in dataFetcherResultToValue) so instrumentation
            // hooks (e.g. beginFieldCompletion.onCompleted) see the original underlying exception.
            val unwrappedThrowable = UnwrapExceptionUtil.unwrapExceptionForError(throwable)
            handleFetchingException(dataFetchingEnvironmentProvider, throwable)
                .map { FieldResolutionResult.fromErrors(it.errors) to unwrappedThrowable }
        }
    }

    private fun Value<FieldResolutionResult>.handleException(
        params: ExecutionParameters,
        field: CollectedField,
    ): Value<FieldResolutionResult> = handleExceptionWithCapture(params, field).map { (frr, _) -> frr }

    /**
     * Handles exceptions from data fetchers and access checks by delegating to the configured handler.
     *
     * @param dataFetchingEnvironmentProvider The environment provider
     * @param exception The exception to handle
     * @return [Value] of [DataFetcherExceptionHandlerResult] containing processed error information
     */
    private fun handleFetchingException(
        dataFetchingEnvironmentProvider: () -> DataFetchingEnvironment,
        exception: Throwable
    ): Value<DataFetcherExceptionHandlerResult> {
        val dfe = dataFetchingEnvironmentProvider()
        val dataFetcherExceptionHandlerParameters = DataFetcherExceptionHandlerParameters.newExceptionParameters()
            .dataFetchingEnvironment(dfe)
            .exception(exception)
            .build()

        return try {
            val fut = dataFetcherExceptionHandler.handleException(dataFetcherExceptionHandlerParameters)
            Value.fromDeferred(fut.asDeferred())
        } catch (e: Exception) {
            val simpleParams = DataFetcherExceptionHandlerParameters.newExceptionParameters()
                .dataFetchingEnvironment(dfe)
                .exception(e)
                .build()
            val fut = SimpleDataFetcherExceptionHandler().handleException(simpleParams)
            Value.fromDeferred(fut.asDeferred())
        }
    }

    /**
     * Completes a single field by completing its value.
     *
     * @param field The field to complete.
     * @param parameters The modern execution parameters.
     * @param fieldResolutionResult The result of fetching the field.
     * @return The [Value] of [FieldCompletionResult] for the completed field.
     */
    @Suppress("TooGenericExceptionCaught")
    fun completeField(
        field: CollectedField,
        parameters: ExecutionParameters,
        fieldResolutionResult: Value<FieldResolutionResult>,
    ): Value<FieldCompletionResult> {
        val executionStepInfo = parameters.executionStepInfo

        val instParams = InstrumentationFieldCompleteParameters(
            parameters.executionContextWithLocalContext,
            parameters.gjParameters,
            { executionStepInfo },
            fieldResolutionResult,
        )

        val fieldCompleteInstCtx = try {
            nonNullCtx(
                parameters.instrumentation.beginFieldCompletion(instParams, parameters.executionContext.instrumentationState)
            )
        } catch (e: Exception) {
            return getFieldCompletionResultForException(e)
        }

        val handledFieldValue = fieldResolutionResult.handleExceptionWithCapture(parameters, field)
        return handledFieldValue.thenCompose { handledPair, _ ->
            val (handled, fetchThrowable) = checkNotNull(handledPair)
            completeValue(field, parameters, Value.fromValue(handled), fieldCompleteInstCtx)
                .thenCompose { completeResult, err ->
                    try {
                        fieldCompleteInstCtx.onCompletedNullable(completeResult?.value, fetchThrowable ?: err)
                        if (completeResult != null) {
                            Value.fromValue(completeResult)
                        } else {
                            Value.fromThrowable(checkNotNull(err))
                        }
                    } catch (e: Exception) {
                        val exceptionError = FieldCompletionException(e, parameters)
                        parameters.errorAccumulator.addAll(exceptionError.graphQLErrors)
                        getFieldCompletionResultForException(exceptionError)
                    }
                }
        }
    }

    /**
     * Completes the value of a field based on its type.
     *
     * @param field The field whose value is to be completed.
     * @param parameters The modern execution parameters.
     * @param fieldResultValue the uncompleted field value
     * @return The [Value] of [FieldCompletionResult] representing the completed value.
     */
    private fun completeValue(
        field: CollectedField,
        parameters: ExecutionParameters,
        fieldResultValue: Value<FieldResolutionResult>,
        fieldCompleteInstCtx: InstrumentationContext<*>?,
    ): Value<FieldCompletionResult> =
        // A Value<FieldResolutionResult> can have a couple of different states:
        //   Throw - an exception was thrown somewhere during execution, perhaps
        //           by the resolver itself or an instrumentation
        //   Non-Throw, but with errors - no exceptions were thrown, however the resolver
        //           returned one or more errors. This can happen
        //   Non-Throw, without errors - no exceptions or graphql errors were generated.
        fieldResultValue.thenCompose { fieldResult, exception ->
            fieldCompleteInstCtx?.onDispatched()
            val unchecked =
                if (exception != null) {
                    // If an exception was thrown, wrap in a FieldCompletionException, add any
                    // errors to the error accumulator, and try to return null
                    val fce = FieldCompletionException(exception, parameters)
                    parameters.errorAccumulator.addAll(fce.graphQLErrors)
                    getFieldCompletionResultForException(fce)
                } else {
                    val (engineResult, errors) = checkNotNull(fieldResult)

                    // if the resolver completed non-exceptionally but returned errors, add them
                    // to the error accumulator
                    if (errors.isNotEmpty()) {
                        parameters.errorAccumulator.addAll(errors)
                    }

                    val result = parameters.executionContext.valueUnboxer.unbox(engineResult)
                    val fieldType = parameters.executionStepInfo.unwrappedNonNullType

                    when {
                        result == null -> completeValueForNull(parameters)

                        GraphQLTypeUtil.isList(fieldType) -> completeValueForList(field, parameters, result)
                        GraphQLTypeUtil.isScalar(fieldType) ->
                            completeValueForScalar(parameters, fieldType as GraphQLScalarType, result)

                        GraphQLTypeUtil.isEnum(fieldType) ->
                            completeValueForEnum(parameters, fieldType as GraphQLEnumType, result)

                        else -> {
                            completeValueForObject(field, parameters, fieldResult)
                        }
                    }
                }

            withNonNullValidation(parameters, unchecked)
        }

    /**
     * Completes a field value when it is null.
     *
     * @param parameters The modern execution parameters.
     * @return The [FieldCompletionResult] representing the null value.
     */
    private fun completeValueForNull(parameters: ExecutionParameters): Value<FieldCompletionResult> = Value.fromValue(FieldCompletionResult.nullValue(parameters))

    private fun getFieldCompletionResultForException(throwable: Throwable): Value<FieldCompletionResult> = Value.fromThrowable(throwable)

    private fun withNonNullValidation(
        parameters: ExecutionParameters,
        result: Value<FieldCompletionResult>
    ): Value<FieldCompletionResult> =
        result.thenCompose { completionResult, originalException ->
            // Early return for non-null types with existing exceptions to avoid duplicate error recording
            if (originalException != null && parameters.executionStepInfo.isNonNullType) {
                return@thenCompose Value.fromThrowable(originalException)
            }

            val fieldResult = completionResult ?: FieldCompletionResult.nullValue(parameters)

            val validationException = runCatching {
                NonNullableFieldValidator.validate(parameters, fieldResult.value)
                null // No exception means validation passed
            }.getOrElse { it }

            when {
                validationException == null -> Value.fromValue(fieldResult)
                fieldResult.isNullableField -> Value.fromValue(FieldCompletionResult.nullValue(parameters))
                else -> Value.fromThrowable(originalException ?: validationException)
            }
        }

    /**
     * Completes a field value when it is a list.
     *
     * @param field The field whose value is a list.
     * @param parameters The modern execution parameters.
     * @param result The result to complete.
     * @return The [Value] of [FieldCompletionResult] representing the list value.
     */
    private fun completeValueForList(
        field: CollectedField,
        parameters: ExecutionParameters,
        result: Any
    ): Value<FieldCompletionResult> {
        @Suppress("UNCHECKED_CAST")
        val cells = checkNotNull(result as? Iterable<Cell>) {
            "Expected data to be an Iterable<Cell>, was ${result.javaClass}."
        }
        val bypassCheck = shouldBypassChecker(field, parameters)
        val listValues = cells.map {
            combineValues(it.getValue(RAW_VALUE_SLOT), it.getValue(ACCESS_CHECK_SLOT), bypassCheck, field.fieldName, parameters.path)
        }
        val instrumentationParams = InstrumentationFieldCompleteParameters(
            parameters.executionContextWithLocalContext,
            parameters.gjParameters,
            { parameters.executionStepInfo },
            listValues
        )
        val completeListCtx = nonNullCtx(
            parameters.instrumentation.beginFieldListCompletion(
                instrumentationParams,
                parameters.executionContext.instrumentationState
            )
        )
        completeListCtx.onDispatched()

        val completedValues = listValues.mapIndexed { i, item ->
            val indexedPath = parameters.path.segment(i)
            val execStepInfoForItem =
                executionStepInfoFactory.newExecutionStepInfoForListElement(parameters.executionStepInfo, indexedPath)
            val newParams = parameters.copy(executionStepInfo = execStepInfoForItem)
            val handledItem = item.handleException(newParams, field)
            completeValue(field, newParams, handledItem, null)
        }

        // Once all items are completed, transform them into a single FieldCompletionResult.
        return Value.waitAll(completedValues)
            .thenCompose { _, throwable ->
                if (throwable != null) {
                    completeListCtx.onCompletedNullable(null, throwable)
                    getFieldCompletionResultForException(throwable)
                } else {
                    val fieldValues = completedValues.map { it.getCompleted() }
                    val listResults = fieldValues.map { it.value }
                    completeListCtx.onCompleted(listResults, null)
                    Value.fromValue(
                        FieldCompletionResult.list(
                            listResults,
                            fieldValues,
                            parameters,
                        )
                    )
                }
            }
    }

    /**
     * Completes a field value when it is a scalar.
     *
     * @param parameters The modern execution parameters.
     * @param scalarType The scalar type of the field.
     * @param result The result to complete.
     * @return The [FieldCompletionResult] representing the scalar value.
     */
    private fun completeValueForScalar(
        parameters: ExecutionParameters,
        scalarType: GraphQLScalarType,
        result: Any
    ): Value<FieldCompletionResult> {
        val serialized = try {
            scalarType.coercing.serialize(
                result,
                parameters.executionContext.graphQLContext,
                parameters.executionContext.locale
            )
        } catch (e: Exception) {
            val err = FieldCompletionException(e, parameters)
            parameters.errorAccumulator += err.graphQLErrors
            return Value.fromThrowable(err)
        }
        return Value.fromValue(
            FieldCompletionResult.scalar(serialized, parameters)
        )
    }

    /**
     * Completes a field value when it is an enum.
     *
     * @param parameters The modern execution parameters.
     * @param enumType The enum type of the field.
     * @param result The result to complete.
     * @return The [FieldCompletionResult] representing the enum value.
     */
    private fun completeValueForEnum(
        parameters: ExecutionParameters,
        enumType: GraphQLEnumType,
        result: Any?
    ): Value<FieldCompletionResult> {
        // Handle enum serialization with schema version skew tolerance
        // During hotswap/MTD, the runtime schema may have enum values that don't exist
        // in compiled tenant code. We validate against the runtime GraphQL schema
        // but avoid deserializing into Java enum types that may not have the value.
        val serialized = when (result) {
            null -> null
            is String -> {
                // String value - validate against runtime GraphQL schema
                if (enumType.getValue(result) != null) {
                    // Valid in runtime schema - use as-is without Java enum conversion
                    // This allows version skew: runtime schema may have values unknown to compiled code
                    result
                } else {
                    // Invalid in runtime schema - this is a real error
                    val err = FieldCompletionException(
                        IllegalArgumentException("Invalid enum value '$result' for type '${enumType.name}'"),
                        parameters
                    )
                    parameters.errorAccumulator += err.graphQLErrors
                    return Value.fromThrowable(err)
                }
            }

            is Enum<*> -> {
                // Java enum instance - extract name and validate
                val enumName = result.name
                if (enumType.getValue(enumName) != null) {
                    enumName
                } else {
                    // Enum instance doesn't exist in runtime schema
                    val err = FieldCompletionException(
                        IllegalArgumentException("Enum value '$enumName' not found in schema type '${enumType.name}'"),
                        parameters
                    )
                    parameters.errorAccumulator += err.graphQLErrors
                    return Value.fromThrowable(err)
                }
            }

            else -> {
                // Unexpected type - try GraphQL Java's serialize as fallback
                try {
                    enumType.serialize(
                        result,
                        parameters.executionContext.graphQLContext,
                        parameters.executionContext.locale
                    ) as String
                } catch (e: Exception) {
                    val err = FieldCompletionException(e, parameters)
                    parameters.errorAccumulator += err.graphQLErrors
                    return Value.fromThrowable(err)
                }
            }
        }

        return Value.fromValue(
            FieldCompletionResult.enum(serialized, parameters)
        )
    }

    /**
     * Completes a field value when it is an object.
     *
     * @param field The field whose value is an object.
     * @param parameters The modern execution parameters.
     * @param result The result to complete.
     * @return The [Value] of [FieldCompletionResult] representing the object value.
     */
    private fun completeValueForObject(
        field: CollectedField,
        parameters: ExecutionParameters,
        result: FieldResolutionResult,
    ): Value<FieldCompletionResult> {
        val traversalParameters = when (val originalSource = result.originalSource) {
            is ParentFieldValue ->
                parameters.forParentFieldTraversal(
                    field,
                    originalSource.parameters,
                    result.localContext,
                    result.resolutionPolicy,
                )
            else ->
                parameters.forObjectTraversal(
                    field,
                    result.engineResult as? ObjectEngineResultImpl
                        ?: throw IllegalStateException("Invariant: Expected ObjectEngineResultImpl for object completion"),
                    result.localContext,
                    originalSource,
                    result.resolutionPolicy,
                )
        }
        return completeObject(traversalParameters)
    }
}
