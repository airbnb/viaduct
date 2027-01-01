package viaduct.engine.runtime2.resolution

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import viaduct.engine.api.EngineObjectData
import viaduct.engine.runtime.observability.ResolverOutputMissingFieldException
import viaduct.engine.runtime2.model.Arguments
import viaduct.engine.runtime2.model.EngineErrorData
import viaduct.engine.runtime2.model.EngineObjectOrErrorData
import viaduct.engine.runtime2.model.EngineResult
import viaduct.engine.runtime2.model.ErrorEngineResult
import viaduct.engine.runtime2.model.MaterializeSelectionForest
import viaduct.engine.runtime2.model.NodeReferenceIdentity
import viaduct.engine.runtime2.model.ObjectEngineResult
import viaduct.engine.runtime2.model.ObjectSelection
import viaduct.engine.runtime2.model.PathComponent
import viaduct.engine.runtime2.model.ResolverOccurrenceId
import viaduct.engine.runtime2.model.ResolverOutputData
import viaduct.engine.runtime2.model.RootFieldReferenceData
import viaduct.engine.runtime2.model.Selection
import viaduct.engine.runtime2.model.SelectionForest
import viaduct.engine.runtime2.model.VariableBinding
import viaduct.engine.runtime2.model.claimReport
import viaduct.engine.runtime2.model.engineObjectDataOf
import viaduct.engine.runtime2.model.guardedBy
import viaduct.engine.runtime2.model.includeAnyReadyAlternative
import viaduct.engine.runtime2.model.materializeSelectionForestOf
import viaduct.engine.runtime2.model.merge
import viaduct.engine.runtime2.model.nodeReferenceIdentityOrNull
import viaduct.engine.runtime2.model.registry.ProviderFragment
import viaduct.engine.runtime2.model.registry.VariableDefinition
import viaduct.engine.runtime2.model.requireQueryTypeDef
import viaduct.engine.runtime2.model.rootFieldReferenceDataOrNull
import viaduct.engine.runtime2.model.schemaTypeOrNull
import viaduct.engine.runtime2.model.selectionForestOf
import viaduct.engine.runtime2.resolution.framework.ResolverInvocationObservation
import viaduct.engine.runtime2.resolution.framework.RootFieldReferenceInvocationObservation
import viaduct.engine.runtime2.resolution.framework.argumentsContainErrorValue
import viaduct.engine.runtime2.resolution.framework.completeValue
import viaduct.engine.runtime2.resolution.framework.fetchGroundedArguments
import viaduct.engine.runtime2.resolution.framework.withAuthoritativeNodeId
import viaduct.errors.FrameworkException
import viaduct.errors.isJvmSignal
import viaduct.errors.resultOfTenantCallSuspend
import viaduct.graphql.schema.ViaductSchema
import viaduct.service.api.spi.GlobalIDCodec

/** Invokes and publishes one already-installed field resolver or root-field reference. */
internal class FieldResolutionLogic(
    private val fieldResolverTask: FieldResolverTask,
) {
    /** Owns the variable bindings that must receive errors if the current invocation fails; the last invocation once the value is published. */
    var currentInvocation =
        fieldResolverTask.publication.sourceOccurrence as? FieldResolverOccurrence
        private set

    /** Validate inside the field-error boundary, before starting any provider-reader work. */
    fun validate() {
        val publication = fieldResolverTask.publication
        val sourceOccurrence = publication.sourceOccurrence
        val selection = sourceOccurrence.selection
        require(selection.key.field.containingDef == publication.oerOccurrence.target.type) {
            "Resolver selection does not belong to its target occurrence"
        }

        val objectFieldPublication =
            sourceOccurrence.publicationPath.lastOrNull() is ObjectEngineResult.ObjectKey
        if (objectFieldPublication) {
            require(publication.oerOccurrence.target.getCell(selection.key) === publication.publicationCell) {
                "Resolver cell does not belong to its target occurrence and selection"
            }
        }

        when (sourceOccurrence) {
            is FieldResolverOccurrence -> {
                val resolver = sourceOccurrence.resolver
                val resolverOccurrenceId = sourceOccurrence.resolverOccurrenceId
                require(resolver.target.field == selection.key.field) {
                    "Resolver field ${resolver.target.field.name} does not match ${selection.key.field.name}"
                }
                require(
                    resolverOccurrenceId ==
                        ResolverOccurrenceId.at(
                            publication.oerOccurrence.root,
                            publication.oerOccurrence.coordinate(selection.key),
                        ),
                ) {
                    "Resolver occurrence ID does not match its target occurrence and selection"
                }
            }
            is RootFieldReferenceOccurrence -> {
                require(sourceOccurrence.reference.targetField in publication.operation.world.resolverRegistry) {
                    "Root-field-reference target has no resolver"
                }
            }
            is PassiveValueOccurrence -> Unit
        }
    }

    fun publishFieldError(cause: Exception) {
        val publication = fieldResolverTask.publication
        currentInvocation?.variableDefinitions?.forEach { definition ->
            if (
                definition.definition == VariableDefinition.FromProvider ||
                definition.definition is VariableDefinition.FromArgument
            ) {
                publication.operation.variableBindings.completeBinding(
                    requireNotNull(definition.variable.instanceId),
                    VariableBinding.Error,
                )
            }
        }
        publication.publicationCell.setActivated(true)
        // Activation itself can fail before the normal no-checker publication. A failed
        // value still needs a terminal null checker result so checked consumers can read its error.
        if (!publication.checkerScheduled) {
            publication.publicationCell.fieldCheckerResult.complete(null)
        }
        publication.operation.completeValue(
            publication.publicationCell,
            publication.sourceOccurrence.publicationPath,
            publication.operation.errorResult(publication.sourceOccurrence.publicationPath, EngineErrorData.of(cause)),
        )
    }

    suspend fun publishResult() {
        val publication = fieldResolverTask.publication
        val sourceOccurrence = publication.sourceOccurrence
        val selection = sourceOccurrence.selection
        val constructionDemand = sourceOccurrence.publicationConstructionDemand
        if (!activatePublication()) return
        val narrowedRootTypes = if (sourceOccurrence is PassiveValueOccurrence) null else narrowedRootTypes(sourceOccurrence)
        // Successor demand includes passive resolver/checker inputs even when the client did not select them.
        val invocationDemand: SelectionForest =
            when (sourceOccurrence) {
                is PassiveValueOccurrence -> sourceOccurrence.invocationDemand
                else -> constructionDemand.successorDemandFromConstructionDemand(
                    publication.operation.world,
                    narrowedRootTypes ?: sourceOccurrence.declaredRootTypes(),
                    publication.operation.engineExecutionContext,
                    publication.operation.demandCache,
                )
            }

        var fieldValue: ResolverOutputData? =
            when (sourceOccurrence) {
                is FieldResolverOccurrence ->
                    runFieldResolver(
                        fieldResolverOccurrence = sourceOccurrence,
                        selection = selection,
                        invocationDemand = invocationDemand,
                    )
                is RootFieldReferenceOccurrence -> sourceOccurrence.reference
                is PassiveValueOccurrence -> sourceOccurrence.value
            }

        if (sourceOccurrence is PassiveValueOccurrence && fieldValue is EngineErrorData &&
            fieldValue.cause is ResolverOutputMissingFieldException
        ) {
            publication.operation.completeValue(
                publication.publicationCell,
                sourceOccurrence.publicationPath,
                publication.operation.missingFieldResult(sourceOccurrence.publicationPath, fieldValue),
            )
            return
        }

        fieldValue = fieldValue.rejectTypesOutside(narrowedRootTypes)
        var authoritativeNodeIdentity: NodeReferenceIdentity? = null
        while (fieldValue is RootFieldReferenceData) {
            val reference = fieldValue
            authoritativeNodeIdentity =
                authoritativeNodeIdentity ?: reference.nodeReferenceIdentityOrNull()
            val invocation =
                prepareRootFieldReferenceInvocation(
                    reference = reference,
                    constructionDemand = constructionDemand.values,
                )
            fieldValue =
                invokeRootFieldResolver(
                    fieldResolverOccurrence = invocation,
                    arguments = reference.arguments,
                    invocationDemand = invocationDemand,
                ).rejectTypesOutside(narrowedRootTypes)
            publication.operation.resolutionObserver.onRootFieldReferenceInvocation?.invoke(
                RootFieldReferenceInvocationObservation(
                    publicationRoot = publication.oerOccurrence.root,
                    publicationPath = sourceOccurrence.publicationPath,
                    reference = reference,
                    invocationRoot = invocation.invocationRoot,
                    invocationPath = invocation.invocationPath,
                    invocationKey = invocation.selection.key,
                    suppliedDemand = invocationDemand,
                )
            )
        }

        fieldValue =
            fieldValue.withAuthoritativeNodeId(
                identity = authoritativeNodeIdentity,
                demand = invocationDemand,
            )

        val passiveValue: EngineResult? =
            publication.operation.passiveValues.resolvePassiveValues(
                creator = fieldResolverTask,
                value = fieldValue,
                root = publication.oerOccurrence.root,
                expectedType = sourceOccurrence.publicationExpectedType,
                path = sourceOccurrence.publicationPath,
                invocationDemand = invocationDemand,
                constructionDemand = constructionDemand,
                parent = publication.oerOccurrence,
            )

        publication.operation.completeValue(publication.publicationCell, sourceOccurrence.publicationPath, passiveValue)
    }

    /** The only types a built-in node lookup can return, or null when checker inputs must cover every declared type. */
    private suspend fun narrowedRootTypes(occurrence: ValueSourceOccurrence): Set<ViaductSchema.Object>? {
        val publication = fieldResolverTask.publication
        val key = occurrence.selection.key
        val registry = publication.operation.world.resolverRegistry
        if (key.field !in registry || !registry.resolver(key.field).returnsTypesNamedByIds) return null
        (occurrence as? RootFieldReferenceOccurrence)?.reference?.nodeReferenceIdentityOrNull()?.let { return setOf(it.type) }
        val arguments = key.fetchGroundedArguments(publication.operation) as? Arguments.Resolved ?: return null
        nodeReferenceIdentityOrNull(key.field, arguments)?.let { return setOf(it.type) }
        // An Airbnb wrapper may return a value that the resolver-supplied Query object already holds, whatever the ids say.
        if (publication.oerOccurrence.additionalContextForResolver != null) return null
        val codec = publication.operation.engineExecutionContext?.globalIDCodec ?: return null
        return key.field.nodeLookupRootTypes(occurrence.declaredRootTypes(), arguments.fieldValues, codec)
    }

    private fun ValueSourceOccurrence.declaredRootTypes(): Set<ViaductSchema.Object> = (publicationExpectedType.baseTypeDef as? ViaductSchema.CompositeTypeDef)?.possibleObjectTypes.orEmpty()

    /**
     * Replaces each object or node reference whose type is not in [expected] with an error. Its checker's inputs were not
     * requested, and a checker that reads a missing input as null could grant access.
     */
    private fun ResolverOutputData?.rejectTypesOutside(expected: Set<ViaductSchema.Object>?): ResolverOutputData? {
        if (expected == null) return this
        if (this is List<*>) return map { it.rejectTypesOutside(expected) }
        val reference = rootFieldReferenceDataOrNull()
        val type =
            if (reference != null) {
                reference.nodeReferenceIdentityOrNull()?.type
            } else {
                (this as? EngineObjectData.Sync)?.schemaTypeOrNull(fieldResolverTask.publication.operation.world.schema)
            }
        if (type == null || type in expected) return this
        return EngineErrorData.of(FrameworkException("Node lookup returned type ${type.name}, which its ids do not name"))
    }

    private suspend fun activatePublication(): Boolean {
        val publication = fieldResolverTask.publication
        val sourceOccurrence = publication.sourceOccurrence
        if (sourceOccurrence.selection.key is ObjectEngineResult.MutationKey) {
            publication.publicationCell.checkActivated()
            return true
        }
        val publicationCellNeedsActivation =
            sourceOccurrence.publicationPath.lastOrNull() is ObjectEngineResult.ObjectKey
        if (!publicationCellNeedsActivation) return true

        val fieldResolverOccurrence = (publication.sourceOccurrence as? FieldResolverOccurrence)
        val fromArgumentVariableIds =
            fieldResolverOccurrence
                ?.variableDefinitions
                ?.filter { definition ->
                    definition.definition is VariableDefinition.FromArgument
                }?.mapTo(linkedSetOf()) { definition ->
                    requireNotNull(definition.variable.instanceId)
                }.orEmpty()
        val activated =
            sourceOccurrence.selection.inclusionCondition.includeAnyReadyAlternative { variable ->
                val variableId = requireNotNull(variable.instanceId)
                if (
                    fieldResolverOccurrence != null &&
                    variableId in fromArgumentVariableIds &&
                    !publication.operation.variableBindings.isBound(variableId)
                ) {
                    val groundedArguments =
                        sourceOccurrence.selection.key.fetchGroundedArguments(publication.operation)
                    completeFromArgumentVariableBindings(fieldResolverOccurrence, groundedArguments)
                }
                when (
                    val variableBinding = publication.operation.variableBindings.fetchBinding(
                        variableId,
                    )
                ) {
                    VariableBinding.Error -> error("Inclusion-condition variable failed")
                    is VariableBinding.Input ->
                        variableBinding.value as? Boolean
                            ?: error("Inclusion-condition variable must contain a Boolean")
                }
            }
        check(publication.publicationCell.setActivated(activated)) {
            "Resolution field-task cell activation was already decided"
        }
        if (
            activated &&
            !publication.checkerScheduled &&
            !publication.publicationCell.fieldCheckerResult.isCompleted
        ) {
            check(publication.publicationCell.fieldCheckerResult.complete(null))
        }
        return activated
    }

    private suspend fun runFieldResolver(
        fieldResolverOccurrence: FieldResolverOccurrence,
        selection: ObjectSelection,
        invocationDemand: SelectionForest,
    ): ResolverOutputData? {
        val publication = fieldResolverTask.publication
        val groundedArguments =
            selection.key.fetchGroundedArguments(publication.operation)
        completeFromArgumentVariableBindings(fieldResolverOccurrence, groundedArguments)
        if (groundedArguments.argumentsContainErrorValue()) {
            bindVariablesProviderResultsWithError(fieldResolverOccurrence)
            // The provider already reported the failure that prevented invocation.
            return EngineErrorData.of().also { it.claimReport() }
        }

        val resolverArguments = groundedArguments as Arguments.Resolved
        val providerError =
            bindVariablesProviderResults(
                fieldResolverOccurrence = fieldResolverOccurrence,
                arguments = resolverArguments,
            )
        if (providerError != null) return providerError

        val objectMaterializationSelections =
            fieldResolverOccurrence.dependencies.instantiateObjectMaterializationSelections(
                fieldResolverOccurrence.resolverOccurrenceId,
            )
        val input: EngineObjectData.Sync =
            publication.oerOccurrence.target.materializeResolverInput(
                operation = publication.operation,
                cycleChecker = publication.operation.cycleChecker,
                selections = objectMaterializationSelections,
                reader =
                    fieldResolverOccurrence.cycleTask,
                resultPath = publication.oerOccurrence.path,
            )
        val queryMaterializationSelections =
            fieldResolverOccurrence.dependencies
                .instantiateQueryMaterializationSelections(
                    fieldResolverOccurrence.resolverOccurrenceId,
                )
        val queryValue = materializeQueryFragment(fieldResolverOccurrence, queryMaterializationSelections)
        publication.operation.resolutionObserver.onResolverInvocation?.invoke(
            ResolverInvocationObservation(
                occurrencePath = fieldResolverOccurrence.publicationPath,
                field = selection.key.field,
                input = input,
                inputSelections = objectMaterializationSelections,
                queryValue = queryValue,
                queryInputSelections = queryMaterializationSelections.guardedBy(fieldResolverOccurrence.selection.inclusionCondition),
                arguments = resolverArguments,
                suppliedDemand = invocationDemand,
                resolverOccurrenceId = fieldResolverOccurrence.resolverOccurrenceId,
            )
        )

        return publication.operation.dispatcher.runTenantCode {
            fieldResolverOccurrence.resolver.invoke(
                input = input,
                queryValue = queryValue,
                arguments = resolverArguments,
                selections = invocationDemand,
                executionContext = fieldResolverTask,
                additionalContextForResolver = publication.oerOccurrence.additionalContextForResolver,
            )
        }
    }

    private suspend fun materializeQueryFragment(
        fieldResolverOccurrence: FieldResolverOccurrence,
        materializationSelections: MaterializeSelectionForest,
    ): EngineObjectData.Sync {
        val publication = fieldResolverTask.publication
        val queryFragment = fieldResolverOccurrence.fragments.queryFragment
        val queryOER = publication.queryOER
            ?: return engineObjectDataOf(publication.operation.world.schema.requireQueryTypeDef())
        check(queryFragment.constructionSelections.isEmpty() || queryOER.isDemanded()) {
            "Nonempty resolver Query fragment has no demanded shared Query OER"
        }
        return queryOER.occurrence.target.materializeResolverInput(
            operation = publication.operation,
            cycleChecker = publication.operation.cycleChecker,
            selections = materializationSelections,
            reader = fieldResolverOccurrence.cycleTask,
            resultPath = emptyList(),
        )
    }

    private fun prepareRootFieldReferenceInvocation(
        reference: RootFieldReferenceData,
        constructionDemand: SelectionForest,
    ): FieldResolverOccurrence {
        val publication = fieldResolverTask.publication
        val invocationRoot = ObjectEngineResult.of(publication.operation.world.schema.requireQueryTypeDef())
        val prefixKeys =
            reference.path.dropLast(1).map { prefixField ->
                ObjectEngineResult.GroundKey.of(prefixField, emptyMap())
            }
        val invocationKey =
            ObjectEngineResult.GroundKey.of(reference.targetField, reference.arguments)
        val invocationPath: List<PathComponent> = prefixKeys + invocationKey
        val resolverOccurrenceId = ResolverOccurrenceId.at(invocationRoot, invocationPath)
        val resolver = publication.operation.world.resolverRegistry.resolver(reference.targetField)
        val dependencies = resolver.dependenciesFor(publication.operation.engineExecutionContext)
        val fragments = dependencies.instantiateFragments(resolverOccurrenceId)
        require(fragments.objectFragment.constructionSelections.isEmpty()) {
            "Root-field-reference target ${reference.targetField.containingDef.name}/" +
                "${reference.targetField.name} must not declare an object fragment"
        }
        require(
            dependencies.variables.values.none { definition ->
                definition is VariableDefinition.FromField &&
                    definition.providerFragment == ProviderFragment.OBJECT
            },
        ) {
            "Root-field-reference target ${reference.targetField.containingDef.name}/" +
                "${reference.targetField.name} must not declare FromObjectField variables"
        }
        val fieldResolverOccurrence =
            FieldResolverOccurrence(
                selection =
                    selectionForestOf(
                        Selection.of(
                            key = invocationKey,
                            possibleTypes = setOf(reference.targetField.containingDef),
                            subselections = constructionDemand,
                        ),
                    ).merge(reference.targetField.containingDef).byKey().getValue(invocationKey),
                invocationRoot = invocationRoot,
                invocationPath = invocationPath,
                resolverOccurrenceId = resolverOccurrenceId,
                resolver = resolver,
                dependencies = dependencies,
                variableDefinitions =
                    dependencies.instantiatedVariableDefinitions(resolverOccurrenceId),
                fragments = fragments,
            )
        declareRootFieldInvocationVariableBindings(fieldResolverOccurrence, reference.arguments)
        return fieldResolverOccurrence
    }

    private fun declareRootFieldInvocationVariableBindings(
        fieldResolverOccurrence: FieldResolverOccurrence,
        arguments: Arguments.Resolved,
    ) {
        val publication = fieldResolverTask.publication
        fieldResolverOccurrence.variableDefinitions.forEach { variableDefinition ->
            val variableId = requireNotNull(variableDefinition.variable.instanceId)
            when (val definition = variableDefinition.definition) {
                VariableDefinition.FromProvider ->
                    publication.operation.variableBindings.declareBinding(variableId)
                is VariableDefinition.FromArgument ->
                    publication.operation.variableBindings.bindVariable(
                        variableId,
                        variableBindingFor(arguments, definition),
                    )
                is VariableDefinition.FromField -> {
                    require(definition.providerFragment == ProviderFragment.QUERY) {
                        "Root-field-reference targets cannot use object-field variables"
                    }
                    publication.operation.variableBindings.declareBinding(variableId)
                }
            }
        }
    }

    private suspend fun invokeRootFieldResolver(
        fieldResolverOccurrence: FieldResolverOccurrence,
        arguments: Arguments.Resolved,
        invocationDemand: SelectionForest,
    ): ResolverOutputData? {
        val publication = fieldResolverTask.publication
        currentInvocation = fieldResolverOccurrence
        val queryProducer = fieldResolverTask.launchIndependentQueryFragmentProducer(fieldResolverOccurrence)
        bindVariablesProviderResults(fieldResolverOccurrence, arguments)?.let { return it }
        val input = engineObjectDataOf(fieldResolverOccurrence.resolver.target.field.containingDef)
        val queryValue =
            when (val value = queryProducer.await()) {
                is EngineObjectOrErrorData.Success -> value.value
                is EngineObjectOrErrorData.Error -> return value.error
            }
        publication.operation.resolutionObserver.onResolverInvocation?.invoke(
            ResolverInvocationObservation(
                occurrencePath = fieldResolverOccurrence.invocationPath,
                field = fieldResolverOccurrence.selection.key.field,
                input = input,
                inputSelections = materializeSelectionForestOf(),
                queryValue = queryValue,
                queryInputSelections =
                    fieldResolverOccurrence.dependencies
                        .instantiateQueryMaterializationSelections(
                            fieldResolverOccurrence.resolverOccurrenceId,
                        ).guardedBy(fieldResolverOccurrence.selection.inclusionCondition),
                arguments = arguments,
                suppliedDemand = invocationDemand,
                resolverOccurrenceId = fieldResolverOccurrence.resolverOccurrenceId,
            )
        )
        return publication.operation.dispatcher.runTenantCode {
            fieldResolverOccurrence.resolver(
                input = input,
                queryValue = queryValue,
                arguments = arguments,
                selections = invocationDemand,
                executionContext = fieldResolverTask,
            )
        }
    }

    // Calls the tenant provider once for this occurrence and publishes its complete variable binding set.
    // A provider failure becomes the owning field's error while also unblocking fragment work.
    private suspend fun bindVariablesProviderResults(
        fieldResolverOccurrence: FieldResolverOccurrence,
        arguments: Arguments.Resolved,
    ): EngineErrorData? {
        val publication = fieldResolverTask.publication
        val provider = fieldResolverOccurrence.dependencies.variablesProvider ?: return null
        val providerDefinitions =
            fieldResolverOccurrence.variableDefinitions.filter { definition ->
                definition.definition == VariableDefinition.FromProvider
            }
        val expectedNames =
            providerDefinitions.mapTo(linkedSetOf()) { definition ->
                definition.variable.variableName
            }
        val values =
            try {
                withVariablesProviderResolutionContext(fieldResolverTask) {
                    publication.operation.dispatcher.runTenantCode { provider(arguments) }
                }
            } catch (exception: Exception) {
                if (exception.isJvmSignal()) throw exception
                currentCoroutineContext().ensureActive()
                bindVariablesProviderResultsWithError(fieldResolverOccurrence)
                return EngineErrorData.of(exception)
            }
        if (values.keys != expectedNames) {
            val extra = values.keys - expectedNames
            val missing = expectedNames - values.keys
            bindVariablesProviderResultsWithError(fieldResolverOccurrence)
            return EngineErrorData.of(
                IllegalStateException(
                    buildString {
                        append("VariablesProvider returned invalid variables.")
                        if (extra.isNotEmpty()) append(" Extra keys: ${extra.joinToString(",")}")
                        if (missing.isNotEmpty()) append(" Missing keys: ${missing.joinToString(",")}")
                    },
                ),
            )
        }
        providerDefinitions.forEach { definition ->
            publication.operation.variableBindings.completeBinding(
                requireNotNull(definition.variable.instanceId),
                values.getValue(definition.variable.variableName),
            )
        }
        return null
    }

    private fun bindVariablesProviderResultsWithError(fieldResolverOccurrence: FieldResolverOccurrence) {
        val publication = fieldResolverTask.publication
        fieldResolverOccurrence.variableDefinitions.forEach { definition ->
            if (definition.definition != VariableDefinition.FromProvider) return@forEach
            publication.operation.variableBindings.completeBinding(
                requireNotNull(definition.variable.instanceId),
                VariableBinding.Error,
            )
        }
    }

    // Fills FromArgument variable bindings that were declared while their owning resolver key was symbolic.
    // Variable bindings for already-ground owners received their values during variable binding declaration.
    private fun completeFromArgumentVariableBindings(
        fieldResolverOccurrence: FieldResolverOccurrence,
        groundedArguments: Arguments.Ground,
    ) {
        val publication = fieldResolverTask.publication
        if (fieldResolverOccurrence.selection.key is ObjectEngineResult.GroundKey) return
        fieldResolverOccurrence.variableDefinitions.forEach { variableDefinition ->
            if (variableDefinition.definition !is VariableDefinition.FromArgument) {
                return@forEach
            }
            val definition = variableDefinition.definition as VariableDefinition.FromArgument
            val variableId = requireNotNull(variableDefinition.variable.instanceId)
            if (publication.operation.variableBindings.isBound(variableId)) return@forEach
            publication.operation.variableBindings.completeBinding(
                variableId,
                variableBindingFor(groundedArguments, definition),
            )
        }
    }
}

internal fun OperationContext.missingFieldResult(
    path: List<PathComponent>,
    error: EngineErrorData
): ErrorEngineResult? {
    val result = errorResult(path, error)
    return result.takeIf { missingFieldErrorsEnabled }
}

/** The types that a built-in `Query.node` or `Query.nodes` lookup can return, or null unless every id names one of [declared]. */
internal suspend fun ViaductSchema.Field.nodeLookupRootTypes(
    declared: Set<ViaductSchema.Object>,
    arguments: Map<String, Any?>,
    codec: GlobalIDCodec,
): Set<ViaductSchema.Object>? {
    if (containingDef.name != "Query") return null
    val ids = when (name) {
        "node" -> listOf(arguments["id"])
        "nodes" -> arguments["ids"] as? List<*> ?: return null
        else -> return null
    }
    val typeNames = ids.mapTo(mutableSetOf()) { id -> (id as? String)?.typeNameOrNull(codec) ?: return null }
    val named = declared.filterTo(mutableSetOf()) { it.name in typeNames }
    return named.takeIf { it.size == typeNames.size }
}

/** Ignores any codec failure, because the lookup decodes the id again and reports it. */
private suspend fun String.typeNameOrNull(codec: GlobalIDCodec): String? = resultOfTenantCallSuspend { codec.deserialize(this).typeName }.getOrNull()
